using System.IO.Compression;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Xml;
using System.Xml.Linq;

namespace Herald.TizenInstaller.Cert;

/// <summary>
/// Loaded Samsung VD intermediate CA certificates cached in a local directory.
/// </summary>
public sealed class SamsungCaBundle : IDisposable
{
    public string AuthorCaPath { get; }
    public string PublicDistributorCaPath { get; }
    public string PartnerDistributorCaPath { get; }
    public X509Certificate2 AuthorCa { get; }
    public X509Certificate2 PublicDistributorCa { get; }
    public X509Certificate2 PartnerDistributorCa { get; }
    public bool LoadedFromCache { get; }

    public SamsungCaBundle(
        string authorCaPath,
        string publicDistributorCaPath,
        string partnerDistributorCaPath,
        X509Certificate2 authorCa,
        X509Certificate2 publicDistributorCa,
        X509Certificate2 partnerDistributorCa,
        bool loadedFromCache)
    {
        AuthorCaPath = authorCaPath;
        PublicDistributorCaPath = publicDistributorCaPath;
        PartnerDistributorCaPath = partnerDistributorCaPath;
        AuthorCa = authorCa;
        PublicDistributorCa = publicDistributorCa;
        PartnerDistributorCa = partnerDistributorCa;
        LoadedFromCache = loadedFromCache;
    }

    public X509Certificate2 GetDistributorCa(SamsungPrivilegeLevel privilegeLevel)
    {
        return privilegeLevel switch
        {
            SamsungPrivilegeLevel.Public => PublicDistributorCa,
            SamsungPrivilegeLevel.Partner => PartnerDistributorCa,
            _ => throw new ArgumentOutOfRangeException(nameof(privilegeLevel), privilegeLevel, "Unsupported privilege level.")
        };
    }

    public void Dispose()
    {
        AuthorCa.Dispose();
        PublicDistributorCa.Dispose();
        PartnerDistributorCa.Dispose();
    }
}

/// <summary>
/// Downloads on demand and caches official Samsung VD intermediate CA certificates from
/// download.tizen.org's extension_info.xml without bundling proprietary CA binaries in Git.
/// </summary>
public sealed class SamsungCaStore
{
    public const string AuthorCaFileName = "vd_tizen_dev_author_ca.cer";
    public const string PublicDistributorCaFileName = "vd_tizen_dev_public2.crt";
    public const string PartnerDistributorCaFileName = "vd_tizen_dev_partner2.crt";

    public const long MaxExtensionXmlBytes = 10L * 1024 * 1024;
    public const long MaxExtensionZipBytes = 100L * 1024 * 1024;
    public const long MaxNestedArchiveBytes = 64L * 1024 * 1024;
    public const int MaxCaFileBytes = 64 * 1024;
    public const int MaxArchiveEntries = 4096;

    private const string ExtensionTargetName = "Samsung Certificate Extension";

    private readonly SamsungCertEndpoints _endpoints;

    public SamsungCaStore(SamsungCertEndpoints? endpoints = null)
    {
        _endpoints = endpoints ?? SamsungCertEndpoints.Default;
    }

    public async Task<SamsungCaBundle> EnsureCaCertificatesAsync(
        string caDir,
        HttpClient http,
        CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(caDir))
        {
            throw new ArgumentException("CA cache directory is required.", nameof(caDir));
        }

        ArgumentNullException.ThrowIfNull(http);

        Directory.CreateDirectory(caDir);

        var authorPath = Path.Combine(caDir, AuthorCaFileName);
        var publicPath = Path.Combine(caDir, PublicDistributorCaFileName);
        var partnerPath = Path.Combine(caDir, PartnerDistributorCaFileName);

        if (TryLoadCachedBundle(authorPath, publicPath, partnerPath, out var cachedBundle))
        {
            return cachedBundle!;
        }

        var extensionInfoUri = SamsungCertEndpoints.ValidateRemoteUri(
            _endpoints.ExtensionInfoUrl,
            _endpoints.AllowInsecureLoopback,
            nameof(_endpoints.ExtensionInfoUrl));

        var xmlText = await DownloadBoundedTextAsync(http, extensionInfoUri, MaxExtensionXmlBytes, "extension_info.xml", ct)
            .ConfigureAwait(false);
        var repoUri = ParseRepositoryUri(xmlText, extensionInfoUri);
        SamsungCertEndpoints.EnsureSafeRemoteUri(repoUri, _endpoints.AllowInsecureLoopback, "Samsung Certificate Extension repository URL");

        var tempZipPath = Path.Combine(Path.GetTempPath(), $"herald-samsung-ca-{Guid.NewGuid():N}.zip");
        try
        {
            await DownloadBoundedFileAsync(http, repoUri, tempZipPath, MaxExtensionZipBytes, "Samsung Certificate Extension archive", ct)
                .ConfigureAwait(false);

            var extracted = ExtractCaCertificatesFromExtensionZip(tempZipPath);

            X509Certificate2? authorCert = null;
            X509Certificate2? publicCert = null;
            X509Certificate2? partnerCert = null;
            try
            {
                authorCert = LoadAndValidateCertificate(extracted.AuthorBytes, AuthorCaFileName);
                publicCert = LoadAndValidateCertificate(extracted.PublicBytes, PublicDistributorCaFileName);
                partnerCert = LoadAndValidateCertificate(extracted.PartnerBytes, PartnerDistributorCaFileName);

                WriteFileAtomically(authorPath, extracted.AuthorBytes);
                WriteFileAtomically(publicPath, extracted.PublicBytes);
                WriteFileAtomically(partnerPath, extracted.PartnerBytes);

                var bundle = new SamsungCaBundle(
                    authorPath,
                    publicPath,
                    partnerPath,
                    authorCert,
                    publicCert,
                    partnerCert,
                    loadedFromCache: false);

                authorCert = null;
                publicCert = null;
                partnerCert = null;
                return bundle;
            }
            finally
            {
                authorCert?.Dispose();
                publicCert?.Dispose();
                partnerCert?.Dispose();
            }
        }
        finally
        {
            TryDeleteFile(tempZipPath);
        }
    }

    private static bool TryLoadCachedBundle(
        string authorPath,
        string publicPath,
        string partnerPath,
        out SamsungCaBundle? bundle)
    {
        bundle = null;
        if (!File.Exists(authorPath) || !File.Exists(publicPath) || !File.Exists(partnerPath))
        {
            return false;
        }

        X509Certificate2? authorCert = null;
        X509Certificate2? publicCert = null;
        X509Certificate2? partnerCert = null;
        try
        {
            var authorBytes = ReadBoundedLocalFile(authorPath, MaxCaFileBytes);
            var publicBytes = ReadBoundedLocalFile(publicPath, MaxCaFileBytes);
            var partnerBytes = ReadBoundedLocalFile(partnerPath, MaxCaFileBytes);

            authorCert = LoadAndValidateCertificate(authorBytes, AuthorCaFileName);
            publicCert = LoadAndValidateCertificate(publicBytes, PublicDistributorCaFileName);
            partnerCert = LoadAndValidateCertificate(partnerBytes, PartnerDistributorCaFileName);

            bundle = new SamsungCaBundle(
                authorPath,
                publicPath,
                partnerPath,
                authorCert,
                publicCert,
                partnerCert,
                loadedFromCache: true);

            authorCert = null;
            publicCert = null;
            partnerCert = null;
            return true;
        }
        catch
        {
            return false;
        }
        finally
        {
            authorCert?.Dispose();
            publicCert?.Dispose();
            partnerCert?.Dispose();
        }
    }

    private static Uri ParseRepositoryUri(string xmlText, Uri baseUri)
    {
        var settings = new XmlReaderSettings
        {
            DtdProcessing = DtdProcessing.Prohibit,
            XmlResolver = null
        };

        XDocument doc;
        try
        {
            using var sr = new StringReader(xmlText);
            using var reader = XmlReader.Create(sr, settings);
            doc = XDocument.Load(reader);
        }
        catch (Exception ex)
        {
            throw new InvalidDataException("Failed to parse Tizen extension_info.xml.", ex);
        }

        var extensionElement = doc.Descendants()
            .FirstOrDefault(e =>
                string.Equals(e.Name.LocalName, "extension", StringComparison.OrdinalIgnoreCase) &&
                e.Elements().Any(c =>
                    string.Equals(c.Name.LocalName, "name", StringComparison.OrdinalIgnoreCase) &&
                    string.Equals(c.Value.Trim(), ExtensionTargetName, StringComparison.OrdinalIgnoreCase)));

        if (extensionElement is null)
        {
            throw new InvalidDataException($"'{ExtensionTargetName}' entry was not found in extension_info.xml.");
        }

        var repoText = extensionElement.Elements()
            .FirstOrDefault(c => string.Equals(c.Name.LocalName, "repository", StringComparison.OrdinalIgnoreCase))
            ?.Value.Trim();

        if (string.IsNullOrWhiteSpace(repoText))
        {
            throw new InvalidDataException($"'{ExtensionTargetName}' entry is missing a <repository> URL.");
        }

        if (Uri.TryCreate(repoText, UriKind.Absolute, out var absoluteUri))
        {
            return absoluteUri;
        }

        if (Uri.TryCreate(baseUri, repoText, out var resolvedUri))
        {
            return resolvedUri;
        }

        throw new InvalidDataException($"Invalid <repository> URL in extension_info.xml: '{repoText}'.");
    }

    private static (byte[] AuthorBytes, byte[] PublicBytes, byte[] PartnerBytes) ExtractCaCertificatesFromExtensionZip(
        string extensionZipPath)
    {
        using var outerZip = ZipFile.OpenRead(extensionZipPath);
        ValidateArchiveEntryCount(outerZip, "Samsung Certificate Extension zip");

        var certAddonEntry = FindNestedCertAddonZip(outerZip)
            ?? throw new InvalidDataException(
                "Samsung Certificate Extension zip does not contain a 'binary/cert-add-on_*.zip' archive.");

        using var certAddonStream = ReadEntryToBoundedMemoryStream(certAddonEntry, MaxNestedArchiveBytes, "cert-add-on zip");
        using var certAddonZip = new ZipArchive(certAddonStream, ZipArchiveMode.Read, leaveOpen: false);
        ValidateArchiveEntryCount(certAddonZip, "cert-add-on zip");

        var jarEntry = FindCommonCertJar(certAddonZip)
            ?? throw new InvalidDataException(
                "cert-add-on zip does not contain a 'plugins/org.tizen.common.cert_*.jar' archive.");

        using var jarStream = ReadEntryToBoundedMemoryStream(jarEntry, MaxNestedArchiveBytes, "org.tizen.common.cert jar");
        using var jarZip = new ZipArchive(jarStream, ZipArchiveMode.Read, leaveOpen: false);
        ValidateArchiveEntryCount(jarZip, "org.tizen.common.cert jar");

        var authorBytes = ReadRequiredCaEntry(jarZip, AuthorCaFileName);
        var publicBytes = ReadRequiredCaEntry(jarZip, PublicDistributorCaFileName);
        var partnerBytes = ReadRequiredCaEntry(jarZip, PartnerDistributorCaFileName);

        return (authorBytes, publicBytes, partnerBytes);
    }

    private static ZipArchiveEntry? FindNestedCertAddonZip(ZipArchive outerZip)
    {
        ZipArchiveEntry? binaryFallback = null;
        ZipArchiveEntry? otherFallback = null;
        foreach (var entry in outerZip.Entries)
        {
            var normalized = NormalizeSafeEntryPath(entry);
            if (normalized is null || !normalized.EndsWith(".zip", StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }

            var fileName = GetFileName(normalized);
            if (!fileName.StartsWith("cert-add-on_", StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }

            if (normalized.StartsWith("binary/", StringComparison.OrdinalIgnoreCase) &&
                fileName.EndsWith("_ubuntu-64.zip", StringComparison.OrdinalIgnoreCase))
            {
                return entry;
            }

            if (normalized.StartsWith("binary/", StringComparison.OrdinalIgnoreCase))
            {
                binaryFallback ??= entry;
            }
            else
            {
                otherFallback ??= entry;
            }
        }

        return binaryFallback ?? otherFallback;
    }

    private static ZipArchiveEntry? FindCommonCertJar(ZipArchive certAddonZip)
    {
        ZipArchiveEntry? fallback = null;
        foreach (var entry in certAddonZip.Entries)
        {
            var normalized = NormalizeSafeEntryPath(entry);
            if (normalized is null || !normalized.EndsWith(".jar", StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }

            var fileName = GetFileName(normalized);
            if (!fileName.StartsWith("org.tizen.common.cert_", StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }

            if (normalized.StartsWith("plugins/", StringComparison.OrdinalIgnoreCase))
            {
                return entry;
            }

            fallback ??= entry;
        }

        return fallback;
    }

    private static byte[] ReadRequiredCaEntry(ZipArchive jarZip, string targetFileName)
    {
        var exactPath = $"res/ca/{targetFileName}";
        var suffixPath = $"/res/ca/{targetFileName}";

        ZipArchiveEntry? match = null;
        foreach (var entry in jarZip.Entries)
        {
            var normalized = NormalizeSafeEntryPath(entry);
            if (normalized is null)
            {
                continue;
            }

            if (string.Equals(normalized, exactPath, StringComparison.OrdinalIgnoreCase))
            {
                match = entry;
                break;
            }

            if (normalized.EndsWith(suffixPath, StringComparison.OrdinalIgnoreCase))
            {
                match ??= entry;
            }
        }

        if (match is null)
        {
            throw new InvalidDataException($"Required Samsung VD CA file 'res/ca/{targetFileName}' was not found in jar.");
        }

        using var ms = ReadEntryToBoundedMemoryStream(match, MaxCaFileBytes, targetFileName);
        return ms.ToArray();
    }

    private static void ValidateArchiveEntryCount(ZipArchive archive, string archiveName)
    {
        if (archive.Entries.Count > MaxArchiveEntries)
        {
            throw new InvalidDataException($"{archiveName} exceeds maximum allowed entry count ({MaxArchiveEntries}).");
        }
    }

    private static string? NormalizeSafeEntryPath(ZipArchiveEntry entry)
    {
        var raw = entry.FullName;
        if (string.IsNullOrEmpty(raw) || raw.Contains('\0', StringComparison.Ordinal))
        {
            return null;
        }

        // Reject Unix symlinks.
        if (((entry.ExternalAttributes >> 16) & 0xF000) == 0xA000)
        {
            return null;
        }

        var normalized = raw.Replace('\\', '/');
        if (normalized.StartsWith('/') || normalized.EndsWith('/'))
        {
            return null;
        }

        var segments = normalized.Split('/');
        foreach (var segment in segments)
        {
            if (segment == "..")
            {
                return null;
            }
        }

        return normalized;
    }

    private static string GetFileName(string normalizedPath)
    {
        var slash = normalizedPath.LastIndexOf('/');
        return slash < 0 ? normalizedPath : normalizedPath[(slash + 1)..];
    }

    private static MemoryStream ReadEntryToBoundedMemoryStream(ZipArchiveEntry entry, long maxBytes, string label)
    {
        if (entry.Length > maxBytes)
        {
            throw new InvalidDataException($"Archive entry '{label}' exceeds maximum allowed size of {maxBytes} bytes.");
        }

        var ms = new MemoryStream();
        try
        {
            using var entryStream = entry.Open();
            var buffer = new byte[16 * 1024];
            long total = 0;
            while (true)
            {
                var read = entryStream.Read(buffer, 0, buffer.Length);
                if (read == 0)
                {
                    break;
                }

                total += read;
                if (total > maxBytes)
                {
                    throw new InvalidDataException($"Archive entry '{label}' exceeds maximum allowed size of {maxBytes} bytes.");
                }

                ms.Write(buffer, 0, read);
            }

            ms.Position = 0;
            return ms;
        }
        catch
        {
            ms.Dispose();
            throw;
        }
    }

    internal static X509Certificate2 LoadAndValidateCertificate(byte[] rawBytes, string label)
    {
        if (rawBytes is null || rawBytes.Length == 0)
        {
            throw new InvalidDataException($"Certificate '{label}' is empty.");
        }

        try
        {
            var cert = new X509Certificate2(rawBytes);
            if (cert.RawData.Length == 0 || string.IsNullOrWhiteSpace(cert.Thumbprint))
            {
                cert.Dispose();
                throw new InvalidDataException($"Certificate '{label}' is not a valid X.509 certificate.");
            }

            return cert;
        }
        catch (Exception firstEx)
        {
            var text = Encoding.UTF8.GetString(rawBytes);
            if (text.Contains("-----BEGIN CERTIFICATE-----", StringComparison.Ordinal))
            {
                try
                {
                    var cert = X509Certificate2.CreateFromPem(text);
                    if (cert.RawData.Length == 0 || string.IsNullOrWhiteSpace(cert.Thumbprint))
                    {
                        cert.Dispose();
                        throw new InvalidDataException($"PEM certificate '{label}' is not valid.");
                    }

                    return cert;
                }
                catch (Exception pemEx)
                {
                    throw new InvalidDataException($"Failed to parse PEM certificate '{label}'.", pemEx);
                }
            }

            throw new InvalidDataException($"Failed to parse X.509 certificate '{label}'.", firstEx);
        }
    }

    private async Task<string> DownloadBoundedTextAsync(
        HttpClient http,
        Uri uri,
        long maxBytes,
        string label,
        CancellationToken ct)
    {
        using var response = await http.GetAsync(uri, HttpCompletionOption.ResponseHeadersRead, ct)
            .ConfigureAwait(false);

        if (response.RequestMessage?.RequestUri is not null)
        {
            SamsungCertEndpoints.EnsureSafeRemoteUri(
                response.RequestMessage.RequestUri,
                _endpoints.AllowInsecureLoopback,
                label);
        }

        response.EnsureSuccessStatusCode();

        if (response.Content.Headers.ContentLength is long contentLength && contentLength > maxBytes)
        {
            throw new InvalidDataException($"{label} exceeds maximum allowed size of {maxBytes} bytes.");
        }

        await using var stream = await response.Content.ReadAsStreamAsync(ct).ConfigureAwait(false);
        using var ms = new MemoryStream();
        await CopyBoundedAsync(stream, ms, maxBytes, label, ct).ConfigureAwait(false);
        return Encoding.UTF8.GetString(ms.ToArray());
    }

    private async Task DownloadBoundedFileAsync(
        HttpClient http,
        Uri uri,
        string destPath,
        long maxBytes,
        string label,
        CancellationToken ct)
    {
        using var response = await http.GetAsync(uri, HttpCompletionOption.ResponseHeadersRead, ct)
            .ConfigureAwait(false);

        if (response.RequestMessage?.RequestUri is not null)
        {
            SamsungCertEndpoints.EnsureSafeRemoteUri(
                response.RequestMessage.RequestUri,
                _endpoints.AllowInsecureLoopback,
                label);
        }

        response.EnsureSuccessStatusCode();

        if (response.Content.Headers.ContentLength is long contentLength && contentLength > maxBytes)
        {
            throw new InvalidDataException($"{label} exceeds maximum allowed size of {maxBytes} bytes.");
        }

        await using var stream = await response.Content.ReadAsStreamAsync(ct).ConfigureAwait(false);
        await using var fs = new FileStream(destPath, FileMode.CreateNew, FileAccess.Write, FileShare.None);
        await CopyBoundedAsync(stream, fs, maxBytes, label, ct).ConfigureAwait(false);
    }

    private static async Task CopyBoundedAsync(
        Stream source,
        Stream destination,
        long maxBytes,
        string label,
        CancellationToken ct)
    {
        var buffer = new byte[32 * 1024];
        long total = 0;
        while (true)
        {
            var read = await source.ReadAsync(buffer, ct).ConfigureAwait(false);
            if (read == 0)
            {
                break;
            }

            total += read;
            if (total > maxBytes)
            {
                throw new InvalidDataException($"{label} exceeds maximum allowed size of {maxBytes} bytes.");
            }

            await destination.WriteAsync(buffer.AsMemory(0, read), ct).ConfigureAwait(false);
        }
    }

    private static byte[] ReadBoundedLocalFile(string path, int maxBytes)
    {
        var info = new FileInfo(path);
        if (info.Length == 0 || info.Length > maxBytes)
        {
            throw new InvalidDataException($"Cached CA file '{Path.GetFileName(path)}' has unexpected size {info.Length}.");
        }

        return File.ReadAllBytes(path);
    }

    private static void WriteFileAtomically(string destinationPath, byte[] bytes)
    {
        var directory = Path.GetDirectoryName(destinationPath)
            ?? throw new InvalidOperationException("Destination path has no parent directory.");
        Directory.CreateDirectory(directory);

        var tempPath = Path.Combine(directory, $".{Path.GetFileName(destinationPath)}.tmp.{Guid.NewGuid():N}");
        try
        {
            File.WriteAllBytes(tempPath, bytes);
            File.Move(tempPath, destinationPath, overwrite: true);
        }
        finally
        {
            TryDeleteFile(tempPath);
        }
    }

    private static void TryDeleteFile(string path)
    {
        try
        {
            if (File.Exists(path))
            {
                File.Delete(path);
            }
        }
        catch
        {
            // Ignore best-effort temp cleanup failure.
        }
    }
}
