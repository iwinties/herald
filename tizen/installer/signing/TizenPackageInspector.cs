using System.Globalization;
using System.IO.Compression;
using System.Text.RegularExpressions;
using System.Xml;
using System.Xml.Linq;

namespace Herald.TizenInstaller.Signing;

public enum TizenPackageKind
{
    Tpk,
    Wgt,
}

public enum TvVersionCompatibility
{
    Compatible,
    TvTooOld,
    Unknown,
}

public sealed record TizenPackageInfo
{
    public required TizenPackageKind PackageType { get; init; }
    public required string PackageId { get; init; }
    public required string AppId { get; init; }
    public required string Version { get; init; }
    public required string ApiVersion { get; init; }
    public required string Label { get; init; }
    public required IReadOnlyList<string> Privileges { get; init; }
    public int EntryCount { get; init; }
    public long TotalUncompressedBytes { get; init; }
    public bool HasAuthorSignature { get; init; }
    public bool HasDistributorSignature { get; init; }

    public string PackageExtension => PackageType == TizenPackageKind.Tpk ? "tpk" : "wgt";
}

public static class TizenPackageInspector
{
    public const int MaxEntryCount = 4096;
    public const long MaxUncompressedBytes = 134_217_728; // 128 MiB
    private const int MaxManifestBytes = 4 * 1024 * 1024; // 4 MiB

    private const uint UnixFileTypeMask = 0xF000u;
    private const uint UnixSymlinkType = 0xA000u;
    private const uint UnixRegularFileType = 0x8000u;
    private const uint UnixDirectoryType = 0x4000u;

    private static readonly XNamespace TpkNamespace = "http://tizen.org/ns/packages";
    private static readonly XNamespace WidgetNamespace = "http://www.w3.org/ns/widgets";
    private static readonly XNamespace TizenWidgetNamespace = "http://tizen.org/ns/widgets";

    private static readonly Regex DistributorSignaturePattern = new(
        @"^signature[0-9]*\.xml$",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    private static readonly Regex DistributorSignatureIgnoreCasePattern = new(
        @"^signature[0-9]*\.xml$",
        RegexOptions.Compiled | RegexOptions.CultureInvariant | RegexOptions.IgnoreCase);

    private static readonly Regex NumericVersionPattern = new(
        @"^[0-9]+(?:\.[0-9]+){0,3}$",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    public static TizenPackageInfo InspectArchive(string packagePath)
    {
        if (string.IsNullOrWhiteSpace(packagePath))
            throw new ArgumentException("Package path must not be empty.", nameof(packagePath));

        using var stream = File.OpenRead(packagePath);
        return InspectArchive(stream);
    }

    public static TizenPackageInfo InspectArchive(Stream archiveStream)
    {
        ArgumentNullException.ThrowIfNull(archiveStream);

        using var archive = new ZipArchive(archiveStream, ZipArchiveMode.Read, leaveOpen: true);
        return InspectArchive(archive);
    }

    internal static TizenPackageInfo InspectArchive(ZipArchive archive)
    {
        ArgumentNullException.ThrowIfNull(archive);

        long totalUncompressed = ValidateArchiveBoundsAndReadTotalBytes(archive);

        ZipArchiveEntry? tpkManifestEntry = null;
        ZipArchiveEntry? wgtConfigEntry = null;
        bool hasAuthorSig = false;
        bool hasDistributorSig = false;

        foreach (ZipArchiveEntry entry in archive.Entries)
        {
            if (entry.FullName.EndsWith('/'))
                continue;

            if (string.Equals(entry.FullName, "tizen-manifest.xml", StringComparison.Ordinal))
                tpkManifestEntry = entry;
            else if (string.Equals(entry.FullName, "config.xml", StringComparison.Ordinal))
                wgtConfigEntry = entry;
            else if (IsAuthorSignaturePath(entry.FullName))
                hasAuthorSig = true;
            else if (IsDistributorSignaturePath(entry.FullName))
                hasDistributorSig = true;
        }

        if (tpkManifestEntry is not null)
        {
            return ParseTpkManifest(
                tpkManifestEntry,
                archive.Entries.Count,
                totalUncompressed,
                hasAuthorSig,
                hasDistributorSig);
        }

        if (wgtConfigEntry is not null)
        {
            return ParseWgtConfig(
                wgtConfigEntry,
                archive.Entries.Count,
                totalUncompressed,
                hasAuthorSig,
                hasDistributorSig);
        }

        throw new InvalidDataException(
            "Archive is neither a Tizen .tpk (missing tizen-manifest.xml) nor a .wgt (missing config.xml).");
    }

    public static TvVersionCompatibility CheckTvVersionCompatibility(
        string? tvPlatformVersion,
        string? packageApiVersion)
    {
        if (!TryParseNumericVersion(tvPlatformVersion, out var tvVersion) ||
            !TryParseNumericVersion(packageApiVersion, out var requiredVersion))
        {
            return TvVersionCompatibility.Unknown;
        }

        return CompareVersions(tvVersion, requiredVersion) >= 0
            ? TvVersionCompatibility.Compatible
            : TvVersionCompatibility.TvTooOld;
    }

    internal static bool IsAuthorSignaturePath(string path) =>
        string.Equals(path, "author-signature.xml", StringComparison.Ordinal);

    internal static bool IsDistributorSignaturePath(string path) =>
        DistributorSignaturePattern.IsMatch(path);

    internal static bool IsAnySignaturePathIgnoreCase(string path) =>
        string.Equals(path, "author-signature.xml", StringComparison.OrdinalIgnoreCase) ||
        DistributorSignatureIgnoreCasePattern.IsMatch(path);

    internal static void ValidateEntrySafety(ZipArchiveEntry entry)
    {
        ValidateEntryPath(entry.FullName);

        uint externalAttr = unchecked((uint)entry.ExternalAttributes);
        uint unixFileType = (externalAttr >> 16) & UnixFileTypeMask;
        if (unixFileType == UnixSymlinkType)
            throw new InvalidDataException($"Archive entry '{entry.FullName}' is a Unix symbolic link, which is not permitted.");

        if (unixFileType != 0 && unixFileType != UnixRegularFileType && unixFileType != UnixDirectoryType)
            throw new InvalidDataException($"Archive entry '{entry.FullName}' has unsupported Unix file type 0x{unixFileType:X4}.");

        if (entry.FullName.EndsWith('/') && entry.Length != 0)
            throw new InvalidDataException($"Archive directory entry '{entry.FullName}' has non-zero declared size.");

        if (entry.Length < 0)
            throw new InvalidDataException($"Archive entry '{entry.FullName}' has negative size.");
    }

    internal static void ValidateEntryPath(string path)
    {
        if (string.IsNullOrEmpty(path))
            throw new InvalidDataException("Archive contains an empty entry path.");

        if (path.IndexOf('\0') >= 0)
            throw new InvalidDataException("Archive contains an entry path with a NUL byte.");

        if (path.StartsWith('/'))
            throw new InvalidDataException($"Archive entry '{path}' must not start with '/'.");

        if (path.IndexOf('\\') >= 0)
            throw new InvalidDataException($"Archive entry '{path}' must not contain backslashes.");

        if (path.Contains("..", StringComparison.Ordinal))
            throw new InvalidDataException($"Archive entry '{path}' contains forbidden '..' traversal sequence.");

        foreach (char ch in path)
        {
            if (ch < 0x20)
                throw new InvalidDataException($"Archive entry '{path}' contains a control character.");
        }

        string trimmed = path.TrimEnd('/');
        if (trimmed.Length == 0)
            throw new InvalidDataException($"Archive entry '{path}' is invalid.");

        string[] segments = trimmed.Split('/');
        foreach (string segment in segments)
        {
            if (segment.Length == 0 || segment == "." || segment == "..")
                throw new InvalidDataException($"Archive entry '{path}' contains an invalid path segment.");
        }
    }

    internal static long ValidateArchiveBoundsAndReadTotalBytes(ZipArchive archive)
    {
        if (archive.Entries.Count == 0)
            throw new InvalidDataException("Archive contains no entries.");

        if (archive.Entries.Count > MaxEntryCount)
            throw new InvalidDataException(
                $"Archive entry count {archive.Entries.Count} exceeds maximum allowed {MaxEntryCount}.");

        var seenPaths = new HashSet<string>(StringComparer.Ordinal);
        long totalDeclaredBytes = 0;
        long totalActualBytes = 0;
        byte[] buffer = new byte[16 * 1024];

        foreach (ZipArchiveEntry entry in archive.Entries)
        {
            ValidateEntrySafety(entry);

            if (!seenPaths.Add(entry.FullName))
                throw new InvalidDataException($"Archive contains duplicate entry '{entry.FullName}'.");

            totalDeclaredBytes += entry.Length;
            if (totalDeclaredBytes > MaxUncompressedBytes)
                throw new InvalidDataException(
                    $"Archive declared uncompressed size exceeds maximum allowed {MaxUncompressedBytes} bytes.");

            if (entry.FullName.EndsWith('/'))
            {
                using Stream dirStream = entry.Open();
                if (dirStream.Read(buffer, 0, 1) != 0)
                    throw new InvalidDataException($"Archive directory entry '{entry.FullName}' contains payload data.");
                continue;
            }

            using Stream entryStream = entry.Open();
            int read;
            while ((read = entryStream.Read(buffer, 0, buffer.Length)) > 0)
            {
                totalActualBytes += read;
                if (totalActualBytes > MaxUncompressedBytes)
                    throw new InvalidDataException(
                        $"Archive uncompressed content exceeds maximum allowed {MaxUncompressedBytes} bytes.");
            }
        }

        return totalActualBytes;
    }

    internal static byte[] ReadEntryBytesBounded(ZipArchiveEntry entry, long maxBytes)
    {
        if (entry.Length > maxBytes)
            throw new InvalidDataException(
                $"Archive entry '{entry.FullName}' exceeds maximum allowed size of {maxBytes} bytes.");

        using Stream input = entry.Open();
        using var output = new MemoryStream(entry.Length > 0 && entry.Length <= int.MaxValue ? (int)entry.Length : 4096);
        byte[] buffer = new byte[16 * 1024];
        long total = 0;
        int read;
        while ((read = input.Read(buffer, 0, buffer.Length)) > 0)
        {
            total += read;
            if (total > maxBytes)
                throw new InvalidDataException(
                    $"Archive entry '{entry.FullName}' decompressed beyond maximum allowed size of {maxBytes} bytes.");

            output.Write(buffer, 0, read);
        }

        return output.ToArray();
    }

    internal static XDocument ParseXmlSafely(byte[] xmlBytes, LoadOptions loadOptions = LoadOptions.None)
    {
        var settings = new XmlReaderSettings
        {
            DtdProcessing = DtdProcessing.Prohibit,
            XmlResolver = null,
            MaxCharactersFromEntities = 1024,
            MaxCharactersInDocument = MaxManifestBytes,
        };

        using var ms = new MemoryStream(xmlBytes, writable: false);
        using var reader = XmlReader.Create(ms, settings);
        return XDocument.Load(reader, loadOptions);
    }

    private static TizenPackageInfo ParseTpkManifest(
        ZipArchiveEntry entry,
        int entryCount,
        long totalUncompressed,
        bool hasAuthorSig,
        bool hasDistributorSig)
    {
        byte[] xmlBytes = ReadEntryBytesBounded(entry, MaxManifestBytes);
        XDocument doc;
        try
        {
            doc = ParseXmlSafely(xmlBytes);
        }
        catch (Exception ex) when (ex is XmlException or InvalidOperationException)
        {
            throw new InvalidDataException("Invalid tizen-manifest.xml.", ex);
        }

        XElement? root = doc.Root;
        if (root is null || root.Name != TpkNamespace + "manifest")
            throw new InvalidDataException(
                "tizen-manifest.xml must have root element 'manifest' in namespace 'http://tizen.org/ns/packages'.");

        string packageId = RequireNonEmptyAttribute(root, "package", "tizen-manifest.xml");
        string version = RequireNonEmptyAttribute(root, "version", "tizen-manifest.xml");
        string apiVersion = root.Attribute("api-version")?.Value.Trim() ?? string.Empty;

        XElement? appElement =
            root.Element(TpkNamespace + "ui-application") ??
            root.Element(TpkNamespace + "service-application") ??
            root.Element(TpkNamespace + "widget-application");

        if (appElement is null)
            throw new InvalidDataException("tizen-manifest.xml is missing a ui-application element.");

        string appId = RequireNonEmptyAttribute(appElement, "appid", "tizen-manifest.xml ui-application");
        string label = SelectDefaultLocalizedText(appElement.Elements(TpkNamespace + "label"));

        var privileges = root.Descendants(TpkNamespace + "privilege")
            .Select(e => e.Value.Trim())
            .Where(v => v.Length > 0)
            .ToArray();

        return new TizenPackageInfo
        {
            PackageType = TizenPackageKind.Tpk,
            PackageId = packageId,
            AppId = appId,
            Version = version,
            ApiVersion = apiVersion,
            Label = label,
            Privileges = privileges,
            EntryCount = entryCount,
            TotalUncompressedBytes = totalUncompressed,
            HasAuthorSignature = hasAuthorSig,
            HasDistributorSignature = hasDistributorSig,
        };
    }

    private static TizenPackageInfo ParseWgtConfig(
        ZipArchiveEntry entry,
        int entryCount,
        long totalUncompressed,
        bool hasAuthorSig,
        bool hasDistributorSig)
    {
        byte[] xmlBytes = ReadEntryBytesBounded(entry, MaxManifestBytes);
        XDocument doc;
        try
        {
            doc = ParseXmlSafely(xmlBytes);
        }
        catch (Exception ex) when (ex is XmlException or InvalidOperationException)
        {
            throw new InvalidDataException("Invalid config.xml.", ex);
        }

        XElement? root = doc.Root;
        if (root is null || root.Name != WidgetNamespace + "widget")
            throw new InvalidDataException(
                "config.xml must have root element 'widget' in namespace 'http://www.w3.org/ns/widgets'.");

        XElement? tizenApp = root.Element(TizenWidgetNamespace + "application");
        if (tizenApp is null)
            throw new InvalidDataException(
                "config.xml is missing a 'tizen:application' element in namespace 'http://tizen.org/ns/widgets'.");

        string appId = RequireNonEmptyAttribute(tizenApp, "id", "config.xml tizen:application");
        string packageId = RequireNonEmptyAttribute(tizenApp, "package", "config.xml tizen:application");
        string apiVersion = tizenApp.Attribute("required_version")?.Value.Trim() ?? string.Empty;
        string version = root.Attribute("version")?.Value.Trim() ?? string.Empty;
        string label = SelectDefaultLocalizedText(root.Elements(WidgetNamespace + "name"));

        var privileges = root.Descendants(TizenWidgetNamespace + "privilege")
            .Select(e => e.Attribute("name")?.Value.Trim() ?? string.Empty)
            .Where(v => v.Length > 0)
            .ToArray();

        return new TizenPackageInfo
        {
            PackageType = TizenPackageKind.Wgt,
            PackageId = packageId,
            AppId = appId,
            Version = version,
            ApiVersion = apiVersion,
            Label = label,
            Privileges = privileges,
            EntryCount = entryCount,
            TotalUncompressedBytes = totalUncompressed,
            HasAuthorSignature = hasAuthorSig,
            HasDistributorSignature = hasDistributorSig,
        };
    }

    private static string RequireNonEmptyAttribute(XElement element, string attributeName, string context)
    {
        string? value = element.Attribute(attributeName)?.Value.Trim();
        if (string.IsNullOrEmpty(value))
            throw new InvalidDataException($"{context} is missing required attribute '{attributeName}'.");
        return value;
    }

    private static string SelectDefaultLocalizedText(IEnumerable<XElement> elements)
    {
        string? fallback = null;
        foreach (XElement element in elements)
        {
            string value = element.Value.Trim();
            if (value.Length == 0)
                continue;

            bool hasLang = element.Attribute(XNamespace.Xml + "lang") is not null;
            if (!hasLang)
                return value;

            fallback ??= value;
        }

        return fallback ?? string.Empty;
    }

    private static bool TryParseNumericVersion(string? raw, out int[] parts)
    {
        parts = Array.Empty<int>();
        if (!HeraldReleaseClient.TryNormalizePlatformVersion(raw, out string normalized))
            return false;

        if (!NumericVersionPattern.IsMatch(normalized))
            return false;

        string[] tokens = normalized.Split('.');
        int[] parsed = new int[4];
        for (int i = 0; i < tokens.Length; i++)
        {
            if (!int.TryParse(tokens[i], NumberStyles.None, CultureInfo.InvariantCulture, out int component))
                return false;
            parsed[i] = component;
        }

        parts = parsed;
        return true;
    }

    private static int CompareVersions(int[] left, int[] right)
    {
        int len = Math.Max(left.Length, right.Length);
        for (int i = 0; i < len; i++)
        {
            int a = i < left.Length ? left[i] : 0;
            int b = i < right.Length ? right[i] : 0;
            int cmp = a.CompareTo(b);
            if (cmp != 0)
                return cmp;
        }

        return 0;
    }
}
