using System.Collections.Concurrent;
using System.Formats.Asn1;
using System.IO.Compression;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Text.RegularExpressions;

namespace Herald.TizenInstaller.Cert;

public enum CertificateProfileStatus
{
    Valid,
    MissingDuid,
    ExpiringSoon,
    Expired,
    MissingFiles
}

/// <summary>
/// Persisted non-secret metadata for a Samsung Tizen certificate profile.
/// Intentionally excludes OAuth tokens and keystore passphrases.
/// </summary>
public sealed record CertificateProfileMetadata
{
    public required string Name { get; init; }
    public required string AuthorName { get; init; }
    public required string Email { get; init; }
    public required SamsungPrivilegeLevel PrivilegeLevel { get; init; }
    public required IReadOnlyList<string> Duids { get; init; }
    public required string AuthorThumbprintSha256 { get; init; }
    public required DateTimeOffset AuthorNotBeforeUtc { get; init; }
    public required DateTimeOffset AuthorNotAfterUtc { get; init; }
    public required DateTimeOffset DistributorNotBeforeUtc { get; init; }
    public required DateTimeOffset DistributorNotAfterUtc { get; init; }
    public required DateTimeOffset CreatedUtc { get; init; }
    public required DateTimeOffset UpdatedUtc { get; init; }
}

/// <summary>The author certificate has to be replaced, which the caller did not allow.</summary>
public sealed class AuthorRotationRequiredException(string message) : InvalidOperationException(message);

/// <summary>
/// Manages local Samsung Tizen certificate profiles under &lt;dataDir&gt;/profiles/&lt;safeName&gt;/
/// with 0600 Unix file permissions, DUID-expansion preserving author.p12, expiry checks,
/// and validated zip backup/restore.
/// </summary>
public sealed partial class CertificateProfileStore
{
    public const string AuthorP12FileName = "author.p12";
    public const string DistributorP12FileName = "distributor.p12";
    public const string DeviceProfileXmlFileName = "device-profile.xml";
    public const string KeystoreKeyFileName = "keystore.key";
    public const string ProfileJsonFileName = "profile.json";

    public const int ExpiringSoonThresholdDays = 30;
    public const long MaxBackupZipBytes = 2L * 1024 * 1024;
    public const long MaxBackupUncompressedBytes = 4L * 1024 * 1024;
    public const int MaxBackupEntries = 32;

    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
        WriteIndented = true,
        Converters = { new JsonStringEnumConverter() }
    };

    private static readonly ConcurrentDictionary<string, SemaphoreSlim> ProcessLocks = new(StringComparer.Ordinal);
    private static readonly TimeSpan ProfileLockTimeout = TimeSpan.FromSeconds(30);

    private static readonly HashSet<string> RequiredBackupEntries = new(StringComparer.Ordinal)
    {
        AuthorP12FileName,
        DistributorP12FileName,
        KeystoreKeyFileName,
        ProfileJsonFileName
    };

    private static readonly HashSet<string> AllowedBackupEntries = new(StringComparer.Ordinal)
    {
        AuthorP12FileName,
        DistributorP12FileName,
        DeviceProfileXmlFileName,
        KeystoreKeyFileName,
        ProfileJsonFileName
    };

    public string DataDir { get; }
    public string ProfilesRootDir { get; }
    public string CaDir { get; }

    public CertificateProfileStore(string dataDir)
    {
        if (string.IsNullOrWhiteSpace(dataDir))
        {
            throw new ArgumentException("Data directory is required.", nameof(dataDir));
        }

        DataDir = Path.GetFullPath(dataDir.Trim());
        ProfilesRootDir = Path.Combine(DataDir, "profiles");
        CaDir = Path.Combine(DataDir, "ca");
    }

    public static string ValidateProfileName(string profileName)
    {
        if (string.IsNullOrWhiteSpace(profileName))
        {
            throw new ArgumentException("Profile name is required.", nameof(profileName));
        }

        var trimmed = profileName.Trim();
        if (!ProfileNameRegex().IsMatch(trimmed))
        {
            throw new ArgumentException(
                $"Invalid profile name '{trimmed}'. Expected 1 to 48 ASCII characters matching [A-Za-z0-9_-].",
                nameof(profileName));
        }

        return trimmed;
    }

    public string GetProfileDirectory(string profileName)
    {
        var safeName = ValidateProfileName(profileName);
        return Path.Combine(ProfilesRootDir, safeName);
    }

    public string GetAuthorP12Path(string profileName) => Path.Combine(GetProfileDirectory(profileName), AuthorP12FileName);
    public string GetDistributorP12Path(string profileName) => Path.Combine(GetProfileDirectory(profileName), DistributorP12FileName);
    public string GetDeviceProfileXmlPath(string profileName) => Path.Combine(GetProfileDirectory(profileName), DeviceProfileXmlFileName);
    public string GetKeystoreKeyPath(string profileName) => Path.Combine(GetProfileDirectory(profileName), KeystoreKeyFileName);
    public string GetProfileJsonPath(string profileName) => Path.Combine(GetProfileDirectory(profileName), ProfileJsonFileName);

    public string ReadPassphrase(string profileName)
    {
        var keyPath = GetKeystoreKeyPath(profileName);
        if (!File.Exists(keyPath))
        {
            throw new FileNotFoundException($"Keystore passphrase file not found for profile '{profileName}'.", keyPath);
        }

        var passphrase = File.ReadAllText(keyPath, Encoding.UTF8).Trim();
        if (string.IsNullOrEmpty(passphrase))
        {
            throw new InvalidDataException($"Keystore passphrase file is empty for profile '{profileName}'.");
        }

        return passphrase;
    }

    public void Save(
        CertificateProfileMetadata metadata,
        byte[] authorP12Bytes,
        byte[] distributorP12Bytes,
        string passphrase,
        byte[]? deviceProfileXmlBytes = null)
    {
        ArgumentNullException.ThrowIfNull(metadata);
        var safeName = ValidateProfileName(metadata.Name);
        using var profileLock = AcquireProfileLockSync(safeName);
        SaveUnlocked(metadata, safeName, authorP12Bytes, distributorP12Bytes, passphrase, deviceProfileXmlBytes: deviceProfileXmlBytes);
    }

    private void SaveUnlocked(
        CertificateProfileMetadata metadata,
        string safeName,
        byte[] authorP12Bytes,
        byte[] distributorP12Bytes,
        string passphrase,
        DateTimeOffset? enforceValidityAtUtc = null,
        byte[]? deviceProfileXmlBytes = null)
    {
        ArgumentNullException.ThrowIfNull(authorP12Bytes);
        ArgumentNullException.ThrowIfNull(distributorP12Bytes);

        if (string.IsNullOrWhiteSpace(passphrase))
        {
            throw new ArgumentException("Keystore passphrase is required.", nameof(passphrase));
        }

        if (deviceProfileXmlBytes is not null)
        {
            SamsungCertClient.ValidateDeviceProfileXml(Encoding.UTF8.GetString(deviceProfileXmlBytes));
        }

        var trimmedPassphrase = passphrase.Trim();
        ValidateMetadata(metadata, safeName);
        var inspected = InspectAndValidateProfileBundles(
            metadata,
            authorP12Bytes,
            distributorP12Bytes,
            trimmedPassphrase,
            enforceNotBeforeUtc: enforceValidityAtUtc ?? DateTimeOffset.UtcNow,
            enforceNotAfterUtc: enforceValidityAtUtc);

        var profileDir = GetProfileDirectory(safeName);
        EnsureRestrictedDirectory(DataDir);
        EnsureRestrictedDirectory(ProfilesRootDir);
        EnsureRestrictedDirectory(profileDir);

        var normalizedMetadata = metadata with
        {
            Name = safeName,
            AuthorThumbprintSha256 = inspected.AuthorThumbprintSha256,
            AuthorNotBeforeUtc = inspected.AuthorNotBeforeUtc,
            AuthorNotAfterUtc = inspected.AuthorNotAfterUtc,
            DistributorNotBeforeUtc = inspected.DistributorNotBeforeUtc,
            DistributorNotAfterUtc = inspected.DistributorNotAfterUtc,
            Duids = inspected.DistributorDuids
        };
        var jsonBytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(normalizedMetadata, JsonOptions));
        var keyBytes = Encoding.UTF8.GetBytes(trimmedPassphrase);

        WriteRestrictedFileAtomically(Path.Combine(profileDir, AuthorP12FileName), authorP12Bytes);
        WriteRestrictedFileAtomically(Path.Combine(profileDir, DistributorP12FileName), distributorP12Bytes);
        var deviceProfilePath = Path.Combine(profileDir, DeviceProfileXmlFileName);
        if (deviceProfileXmlBytes is not null)
        {
            WriteRestrictedFileAtomically(deviceProfilePath, deviceProfileXmlBytes);
        }
        else
        {
            TryDeleteFile(deviceProfilePath);
        }

        WriteRestrictedFileAtomically(Path.Combine(profileDir, KeystoreKeyFileName), keyBytes);
        WriteRestrictedFileAtomically(Path.Combine(profileDir, ProfileJsonFileName), jsonBytes);
    }

    public CertificateProfileMetadata? Load(string profileName)
    {
        var safeName = ValidateProfileName(profileName);
        var jsonPath = GetProfileJsonPath(safeName);
        if (!File.Exists(jsonPath))
        {
            return null;
        }

        var jsonText = File.ReadAllText(jsonPath, Encoding.UTF8);
        var metadata = ParseMetadataJson(jsonText);
        if (!string.Equals(metadata.Name, safeName, StringComparison.Ordinal))
        {
            throw new InvalidDataException(
                $"Profile metadata name '{metadata.Name}' does not match directory name '{safeName}'.");
        }

        return metadata;
    }

    public IReadOnlyList<CertificateProfileMetadata> List()
    {
        if (!Directory.Exists(ProfilesRootDir))
        {
            return Array.Empty<CertificateProfileMetadata>();
        }

        var results = new List<CertificateProfileMetadata>();
        foreach (var dir in Directory.EnumerateDirectories(ProfilesRootDir))
        {
            var dirName = Path.GetFileName(dir);
            if (!ProfileNameRegex().IsMatch(dirName))
            {
                continue;
            }

            var jsonPath = Path.Combine(dir, ProfileJsonFileName);
            if (!File.Exists(jsonPath))
            {
                continue;
            }

            try
            {
                var loaded = Load(dirName);
                if (loaded is not null)
                {
                    results.Add(loaded);
                }
            }
            catch (Exception ex) when (ex is InvalidDataException or JsonException or IOException)
            {
                // Skip unreadable profile directories during listing.
            }
        }

        results.Sort((a, b) => string.CompareOrdinal(a.Name, b.Name));
        return results;
    }

    public CertificateProfileStatus EvaluateStatus(
        string profileName,
        string? targetDuid = null,
        DateTimeOffset? nowUtc = null)
    {
        var profile = Load(profileName);
        if (profile is null)
        {
            return CertificateProfileStatus.MissingFiles;
        }

        return EvaluateStatus(profile, targetDuid, nowUtc);
    }

    public CertificateProfileStatus EvaluateStatus(
        CertificateProfileMetadata profile,
        string? targetDuid = null,
        DateTimeOffset? nowUtc = null)
    {
        ArgumentNullException.ThrowIfNull(profile);

        string profileDir;
        try
        {
            profileDir = GetProfileDirectory(profile.Name);
        }
        catch (ArgumentException)
        {
            return CertificateProfileStatus.MissingFiles;
        }

        if (!AllProfileFilesExist(profileDir))
        {
            return CertificateProfileStatus.MissingFiles;
        }

        // Verify actual PKCS#12 bundles (roles, SAN DUIDs, real certificate validity) rather than trusting profile.json alone.
        InspectedProfileBundles inspected;
        try
        {
            var passphrase = File.ReadAllText(Path.Combine(profileDir, KeystoreKeyFileName), Encoding.UTF8).Trim();
            var authorBytes = File.ReadAllBytes(Path.Combine(profileDir, AuthorP12FileName));
            var distBytes = File.ReadAllBytes(Path.Combine(profileDir, DistributorP12FileName));
            inspected = InspectAndValidateProfileBundles(profile, authorBytes, distBytes, passphrase);
        }
        catch (Exception)
        {
            return CertificateProfileStatus.MissingFiles;
        }

        var now = nowUtc ?? DateTimeOffset.UtcNow;
        var latestNotBefore = inspected.AuthorNotBeforeUtc > inspected.DistributorNotBeforeUtc
            ? inspected.AuthorNotBeforeUtc
            : inspected.DistributorNotBeforeUtc;
        var earliestExpiry = inspected.AuthorNotAfterUtc < inspected.DistributorNotAfterUtc
            ? inspected.AuthorNotAfterUtc
            : inspected.DistributorNotAfterUtc;

        if (now < latestNotBefore || now >= earliestExpiry)
        {
            return CertificateProfileStatus.Expired;
        }

        if (!string.IsNullOrWhiteSpace(targetDuid))
        {
            var trimmedDuid = targetDuid.Trim();
            if (!inspected.DistributorDuids.Contains(trimmedDuid, StringComparer.Ordinal))
            {
                return CertificateProfileStatus.MissingDuid;
            }
        }

        if (earliestExpiry - now <= TimeSpan.FromDays(ExpiringSoonThresholdDays))
        {
            return CertificateProfileStatus.ExpiringSoon;
        }

        return CertificateProfileStatus.Valid;
    }

    /// <summary>
    /// Whether renewing this profile needs a new author certificate, because the saved one is missing, unreadable or
    /// expired. A new one cannot update the Herald app that is already on a TV.
    /// </summary>
    public bool NeedsAuthorRotation(string profileName, DateTimeOffset? nowUtc = null)
    {
        var profileDir = GetProfileDirectory(ValidateProfileName(profileName));
        return new[] { AuthorP12FileName, DistributorP12FileName, KeystoreKeyFileName, ProfileJsonFileName }
                .Any(name => File.Exists(Path.Combine(profileDir, name))) &&
            !(File.Exists(Path.Combine(profileDir, AuthorP12FileName)) &&
                TryVerifyReusableAuthor(profileDir, nowUtc ?? DateTimeOffset.UtcNow, out _, out _));
    }

    public async Task<CertificateProfileMetadata> ProvisionOrExpandAsync(
        string profileName,
        SamsungOAuthResult oauth,
        string authorName,
        IEnumerable<string> targetDuids,
        SamsungPrivilegeLevel privilegeLevel,
        SamsungCertClient certClient,
        SamsungCaStore caStore,
        HttpClient http,
        string? fallbackEmail = null,
        DateTimeOffset? nowUtc = null,
        CancellationToken ct = default,
        bool allowAuthorRotation = false)
    {
        var safeName = ValidateProfileName(profileName);
        ArgumentNullException.ThrowIfNull(oauth);
        ArgumentNullException.ThrowIfNull(targetDuids);
        ArgumentNullException.ThrowIfNull(certClient);
        ArgumentNullException.ThrowIfNull(caStore);
        ArgumentNullException.ThrowIfNull(http);

        using var profileLock = await AcquireProfileLockAsync(safeName, ct).ConfigureAwait(false);

        var now = nowUtc ?? DateTimeOffset.UtcNow;
        var profileDir = GetProfileDirectory(safeName);
        var existing = TryLoadExistingProfile(safeName);
        var authorPath = Path.Combine(profileDir, AuthorP12FileName);
        var distPath = Path.Combine(profileDir, DistributorP12FileName);
        var keyPath = Path.Combine(profileDir, KeystoreKeyFileName);
        var jsonPath = Path.Combine(profileDir, ProfileJsonFileName);

        bool authorFileExists = File.Exists(authorPath);
        bool anyProfileFileExists = authorFileExists || File.Exists(distPath) || File.Exists(keyPath) || File.Exists(jsonPath);

        if (authorFileExists &&
            TryVerifyReusableAuthor(profileDir, now, out var existingPassphrase, out var authorInfo))
        {
            // Recover existing DUIDs from profile.json and/or distributor.p12 SANs so partial loss never drops TVs or author identity.
            var priorDuids = RecoverExistingDuids(existing, distPath, existingPassphrase);
            var mergedDuids = SamsungCertClient.ValidateDuids(priorDuids.Concat(targetDuids));
            var resolvedEmail = ResolveEmail(oauth.Email, fallbackEmail, existing?.Email);
            var resolvedAuthorName = !string.IsNullOrWhiteSpace(existing?.AuthorName)
                ? existing.AuthorName
                : (!string.IsNullOrWhiteSpace(authorInfo.CommonName) ? authorInfo.CommonName : authorName.Trim());
            if (string.IsNullOrWhiteSpace(resolvedAuthorName))
            {
                resolvedAuthorName = "Herald";
            }

            using var caBundle = await caStore.EnsureCaCertificatesAsync(CaDir, http, ct).ConfigureAwait(false);
            var (distRsa, distCsrPem) = SamsungCertClient.CreateDistributorCsr(resolvedEmail, mergedDuids);
            using (distRsa)
            {
                var deviceProfileXmlBytes = await TryRequestDeviceProfileXmlAsync(
                    certClient,
                    oauth.AccessToken,
                    oauth.UserId,
                    privilegeLevel,
                    distCsrPem,
                    ct).ConfigureAwait(false);

                using var distLeaf = await certClient.RequestDistributorCertAsync(
                    oauth.AccessToken,
                    oauth.UserId,
                    privilegeLevel,
                    distCsrPem,
                    ct).ConfigureAwait(false);

                var distP12 = SamsungCertClient.BuildPkcs12(
                    distLeaf,
                    distRsa,
                    caBundle.GetDistributorCa(privilegeLevel),
                    existingPassphrase);

                var validationNow = nowUtc ?? DateTimeOffset.UtcNow;
                var updated = new CertificateProfileMetadata
                {
                    Name = safeName,
                    AuthorName = resolvedAuthorName,
                    Email = resolvedEmail,
                    PrivilegeLevel = privilegeLevel,
                    Duids = mergedDuids,
                    AuthorThumbprintSha256 = authorInfo.ThumbprintSha256,
                    AuthorNotBeforeUtc = authorInfo.NotBeforeUtc,
                    AuthorNotAfterUtc = authorInfo.NotAfterUtc,
                    DistributorNotBeforeUtc = ToUtcOffset(distLeaf.NotBefore),
                    DistributorNotAfterUtc = ToUtcOffset(distLeaf.NotAfter),
                    CreatedUtc = existing?.CreatedUtc ?? validationNow,
                    UpdatedUtc = validationNow
                };

                var authorBytes = File.ReadAllBytes(authorPath);
                InspectAndValidateProfileBundles(
                    updated,
                    authorBytes,
                    distP12,
                    existingPassphrase,
                    enforceNotBeforeUtc: validationNow,
                    enforceNotAfterUtc: validationNow);
                var jsonBytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(updated, JsonOptions));

                // Reuse existing author.p12 and keystore.key untouched; update distributor.p12, device-profile.xml, and profile.json.
                WriteRestrictedFileAtomically(distPath, distP12);
                var deviceProfilePath = Path.Combine(profileDir, DeviceProfileXmlFileName);
                if (deviceProfileXmlBytes is not null)
                {
                    WriteRestrictedFileAtomically(deviceProfilePath, deviceProfileXmlBytes);
                }
                else
                {
                    TryDeleteFile(deviceProfilePath);
                }

                WriteRestrictedFileAtomically(jsonPath, jsonBytes);
                return updated;
            }
        }

        if (anyProfileFileExists && !allowAuthorRotation)
        {
            throw new AuthorRotationRequiredException(
                $"Existing certificate profile '{safeName}' cannot reuse author.p12 (missing, unreadable, or expired). " +
                "Refusing to silently replace the Author identity because replacing author.p12 breaks in-place TV upgrades ([118, -22]). " +
                "Restore a backup zip or explicitly confirm author rotation.");
        }

        {
            if (string.IsNullOrWhiteSpace(authorName))
            {
                throw new ArgumentException("Author name is required when creating a new certificate profile.", nameof(authorName));
            }

            string? existingPassphraseForRecovery = null;
            if (File.Exists(keyPath))
            {
                try
                {
                    var loadedKey = File.ReadAllText(keyPath, Encoding.UTF8).Trim();
                    if (!string.IsNullOrEmpty(loadedKey))
                    {
                        existingPassphraseForRecovery = loadedKey;
                    }
                }
                catch
                {
                    // Best-effort passphrase read for SAN reconciliation during explicit rotation.
                }
            }

            var recoveredDuids = RecoverExistingDuids(existing, distPath, existingPassphraseForRecovery);
            var combinedInput = recoveredDuids.Concat(targetDuids);
            var validDuids = SamsungCertClient.ValidateDuids(combinedInput);
            var resolvedEmail = ResolveEmail(oauth.Email, fallbackEmail, existing?.Email);

            using var caBundle = await caStore.EnsureCaCertificatesAsync(CaDir, http, ct).ConfigureAwait(false);
            var passphrase = GeneratePassphrase();

            byte[] authorP12;
            string authorThumbprintSha256;
            DateTimeOffset authorNotBeforeUtc;
            DateTimeOffset authorNotAfterUtc;

            var (authorRsa, authorCsrPem) = SamsungCertClient.CreateAuthorCsr(new AuthorCsrInfo(authorName.Trim()));
            using (authorRsa)
            {
                using var authorLeaf = await certClient.RequestAuthorCertAsync(
                    oauth.AccessToken,
                    oauth.UserId,
                    authorCsrPem,
                    ct).ConfigureAwait(false);

                authorP12 = SamsungCertClient.BuildPkcs12(authorLeaf, authorRsa, caBundle.AuthorCa, passphrase);
                authorThumbprintSha256 = authorLeaf.GetCertHashString(HashAlgorithmName.SHA256).ToUpperInvariant();
                authorNotBeforeUtc = ToUtcOffset(authorLeaf.NotBefore);
                authorNotAfterUtc = ToUtcOffset(authorLeaf.NotAfter);
            }

            byte[] distP12;
            byte[]? deviceProfileXmlBytes;
            DateTimeOffset distNotBeforeUtc;
            DateTimeOffset distNotAfterUtc;

            var (distRsa, distCsrPem) = SamsungCertClient.CreateDistributorCsr(resolvedEmail, validDuids);
            using (distRsa)
            {
                deviceProfileXmlBytes = await TryRequestDeviceProfileXmlAsync(
                    certClient,
                    oauth.AccessToken,
                    oauth.UserId,
                    privilegeLevel,
                    distCsrPem,
                    ct).ConfigureAwait(false);

                using var distLeaf = await certClient.RequestDistributorCertAsync(
                    oauth.AccessToken,
                    oauth.UserId,
                    privilegeLevel,
                    distCsrPem,
                    ct).ConfigureAwait(false);

                distP12 = SamsungCertClient.BuildPkcs12(
                    distLeaf,
                    distRsa,
                    caBundle.GetDistributorCa(privilegeLevel),
                    passphrase);
                distNotBeforeUtc = ToUtcOffset(distLeaf.NotBefore);
                distNotAfterUtc = ToUtcOffset(distLeaf.NotAfter);
            }

            var validationNow = nowUtc ?? DateTimeOffset.UtcNow;
            var metadata = new CertificateProfileMetadata
            {
                Name = safeName,
                AuthorName = authorName.Trim(),
                Email = resolvedEmail,
                PrivilegeLevel = privilegeLevel,
                Duids = validDuids,
                AuthorThumbprintSha256 = authorThumbprintSha256,
                AuthorNotBeforeUtc = authorNotBeforeUtc,
                AuthorNotAfterUtc = authorNotAfterUtc,
                DistributorNotBeforeUtc = distNotBeforeUtc,
                DistributorNotAfterUtc = distNotAfterUtc,
                CreatedUtc = existing?.CreatedUtc ?? validationNow,
                UpdatedUtc = validationNow
            };

            SaveUnlocked(
                metadata,
                safeName,
                authorP12,
                distP12,
                passphrase,
                enforceValidityAtUtc: validationNow,
                deviceProfileXmlBytes: deviceProfileXmlBytes);
            return metadata;
        }
    }

    public void ExportBackupZip(string profileName, string destZipPath)
    {
        var safeName = ValidateProfileName(profileName);
        if (string.IsNullOrWhiteSpace(destZipPath))
        {
            throw new ArgumentException("Destination zip path is required.", nameof(destZipPath));
        }

        using var profileLock = AcquireProfileLockSync(safeName);

        var profileDir = GetProfileDirectory(safeName);
        if (!AllProfileFilesExist(profileDir))
        {
            throw new FileNotFoundException($"Profile '{safeName}' is incomplete or does not exist.", profileDir);
        }

        var metadata = Load(safeName)
            ?? throw new FileNotFoundException($"Profile '{safeName}' metadata could not be loaded.");
        var passphrase = ReadPassphrase(safeName);

        var authorBytes = File.ReadAllBytes(Path.Combine(profileDir, AuthorP12FileName));
        var distBytes = File.ReadAllBytes(Path.Combine(profileDir, DistributorP12FileName));
        var deviceProfilePath = Path.Combine(profileDir, DeviceProfileXmlFileName);
        byte[]? deviceProfileBytes = File.Exists(deviceProfilePath) ? File.ReadAllBytes(deviceProfilePath) : null;
        var keyBytes = Encoding.UTF8.GetBytes(passphrase);
        var jsonBytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(metadata, JsonOptions));

        InspectAndValidateProfileBundles(
            metadata,
            authorBytes,
            distBytes,
            passphrase,
            enforceNotBeforeUtc: DateTimeOffset.UtcNow);

        var fullDest = Path.GetFullPath(destZipPath);
        var destDir = Path.GetDirectoryName(fullDest)
            ?? throw new InvalidOperationException("Destination path has no parent directory.");
        Directory.CreateDirectory(destDir);

        var tempZip = Path.Combine(destDir, $".{Path.GetFileName(fullDest)}.tmp.{Guid.NewGuid():N}");
        try
        {
            using (var fs = CreateRestrictedWriteStream(tempZip))
            using (var archive = new ZipArchive(fs, ZipArchiveMode.Create, leaveOpen: false))
            {
                WriteZipEntry(archive, AuthorP12FileName, authorBytes);
                WriteZipEntry(archive, DistributorP12FileName, distBytes);
                if (deviceProfileBytes is not null)
                {
                    WriteZipEntry(archive, DeviceProfileXmlFileName, deviceProfileBytes);
                }

                WriteZipEntry(archive, KeystoreKeyFileName, keyBytes);
                WriteZipEntry(archive, ProfileJsonFileName, jsonBytes);
            }

            ApplyRestrictedFilePermissions(tempZip);
            File.Move(tempZip, fullDest, overwrite: true);
        }
        finally
        {
            TryDeleteFile(tempZip);
        }
    }

    public CertificateProfileMetadata ImportBackupZip(string zipPath, bool overwrite = false)
    {
        if (string.IsNullOrWhiteSpace(zipPath))
        {
            throw new ArgumentException("Backup zip path is required.", nameof(zipPath));
        }

        if (!File.Exists(zipPath))
        {
            throw new FileNotFoundException("Backup zip file was not found.", zipPath);
        }

        var fileInfo = new FileInfo(zipPath);
        if (fileInfo.Length == 0 || fileInfo.Length > MaxBackupZipBytes)
        {
            throw new InvalidDataException(
                $"Backup zip file size ({fileInfo.Length} bytes) must be between 1 and {MaxBackupZipBytes} bytes.");
        }

        var entries = new Dictionary<string, byte[]>(StringComparer.Ordinal);
        long totalUncompressed = 0;

        using (var fs = File.OpenRead(zipPath))
        using (var archive = new ZipArchive(fs, ZipArchiveMode.Read, leaveOpen: false))
        {
            if (archive.Entries.Count == 0 || archive.Entries.Count > MaxBackupEntries)
            {
                throw new InvalidDataException(
                    $"Backup zip entry count ({archive.Entries.Count}) is outside allowed bounds (1..{MaxBackupEntries}).");
            }

            foreach (var entry in archive.Entries)
            {
                ValidateSafeBackupEntry(entry);

                if (!AllowedBackupEntries.Contains(entry.FullName))
                {
                    throw new InvalidDataException($"Backup zip contains unexpected entry '{entry.FullName}'.");
                }

                if (entries.ContainsKey(entry.FullName))
                {
                    throw new InvalidDataException($"Backup zip contains duplicate entry '{entry.FullName}'.");
                }

                var bytes = ReadBoundedEntry(entry, ref totalUncompressed, MaxBackupUncompressedBytes);
                entries[entry.FullName] = bytes;
            }
        }

        foreach (var required in RequiredBackupEntries)
        {
            if (!entries.ContainsKey(required))
            {
                throw new InvalidDataException($"Backup zip is missing required file '{required}'.");
            }
        }

        var metadata = ParseMetadataJson(Encoding.UTF8.GetString(entries[ProfileJsonFileName]));
        var safeName = ValidateProfileName(metadata.Name);
        ValidateMetadata(metadata, safeName);

        var passphrase = Encoding.UTF8.GetString(entries[KeystoreKeyFileName]).Trim();
        if (string.IsNullOrEmpty(passphrase))
        {
            throw new InvalidDataException("Backup zip keystore.key is empty.");
        }

        using var profileLock = AcquireProfileLockSync(safeName);

        var targetDir = GetProfileDirectory(safeName);
        if (!overwrite && Directory.Exists(targetDir) && HasAnyProfileArtifact(targetDir))
        {
            throw new IOException($"Certificate profile '{safeName}' already exists (or has existing certificate files). Pass overwrite=true to replace it.");
        }

        var inspected = InspectAndValidateProfileBundles(
            metadata,
            entries[AuthorP12FileName],
            entries[DistributorP12FileName],
            passphrase,
            enforceNotBeforeUtc: DateTimeOffset.UtcNow);

        var normalized = metadata with
        {
            Name = safeName,
            AuthorThumbprintSha256 = inspected.AuthorThumbprintSha256,
            AuthorNotBeforeUtc = inspected.AuthorNotBeforeUtc,
            AuthorNotAfterUtc = inspected.AuthorNotAfterUtc,
            DistributorNotBeforeUtc = inspected.DistributorNotBeforeUtc,
            DistributorNotAfterUtc = inspected.DistributorNotAfterUtc,
            Duids = inspected.DistributorDuids
        };

        entries.TryGetValue(DeviceProfileXmlFileName, out var importedDeviceProfileBytes);
        SaveUnlocked(
            normalized,
            safeName,
            entries[AuthorP12FileName],
            entries[DistributorP12FileName],
            passphrase,
            deviceProfileXmlBytes: importedDeviceProfileBytes);
        return normalized;
    }

    private static async Task<byte[]?> TryRequestDeviceProfileXmlAsync(
        SamsungCertClient certClient,
        string accessToken,
        string userId,
        SamsungPrivilegeLevel privilegeLevel,
        string distCsrPem,
        CancellationToken ct)
    {
        try
        {
            var xml = await certClient.RequestDeviceProfileXmlAsync(
                accessToken,
                userId,
                privilegeLevel,
                distCsrPem,
                ct).ConfigureAwait(false);
            return Encoding.UTF8.GetBytes(xml);
        }
        catch (SamsungCertRequestException ex) when (
            ex.StatusCode is System.Net.HttpStatusCode.NotFound
            or System.Net.HttpStatusCode.Gone
            or System.Net.HttpStatusCode.NotImplemented)
        {
            // Graceful fallback for servers that only expose v3/distributors (Tizen 5.0+ TVs do not need device-profile.xml).
            return null;
        }
    }

    private CertificateProfileMetadata? TryLoadExistingProfile(string safeName)
    {
        try
        {
            return Load(safeName);
        }
        catch (Exception ex) when (ex is InvalidDataException or JsonException or IOException)
        {
            return null;
        }
    }

    private sealed record ReusableAuthorInfo(
        string ThumbprintSha256,
        string? CommonName,
        DateTimeOffset NotBeforeUtc,
        DateTimeOffset NotAfterUtc);

    private sealed record InspectedProfileBundles(
        string AuthorThumbprintSha256,
        DateTimeOffset AuthorNotBeforeUtc,
        DateTimeOffset AuthorNotAfterUtc,
        DateTimeOffset DistributorNotBeforeUtc,
        DateTimeOffset DistributorNotAfterUtc,
        IReadOnlyList<string> DistributorDuids);

    private static IReadOnlyList<string> RecoverExistingDuids(
        CertificateProfileMetadata? existing,
        string distP12Path,
        string? passphrase)
    {
        var merged = new List<string>();
        var seen = new HashSet<string>(StringComparer.Ordinal);

        void AddRange(IEnumerable<string> items)
        {
            foreach (var duid in items)
            {
                if (!string.IsNullOrWhiteSpace(duid) && seen.Add(duid))
                {
                    merged.Add(duid);
                }
            }
        }

        // Reconcile BOTH profile.json metadata and actual distributor.p12 SAN entries so stale
        // metadata can never silently drop TVs already covered by distributor.p12.
        if (existing is not null && existing.Duids.Count > 0)
        {
            AddRange(existing.Duids);
        }

        if (!string.IsNullOrEmpty(passphrase) && File.Exists(distP12Path))
        {
            try
            {
                var distBytes = File.ReadAllBytes(distP12Path);
                var collection = new X509Certificate2Collection();
                try
                {
                    collection.Import(distBytes, passphrase, X509KeyStorageFlags.EphemeralKeySet);
                    var leaf = collection.OfType<X509Certificate2>().FirstOrDefault(c => c.HasPrivateKey);
                    if (leaf is not null)
                    {
                        AddRange(ExtractDuidsFromSan(leaf));
                    }
                }
                finally
                {
                    foreach (var cert in collection)
                    {
                        cert.Dispose();
                    }
                }
            }
            catch
            {
                // Best-effort SAN reconciliation; keep metadata DUIDs if distributor.p12 is unreadable.
            }
        }

        return merged;
    }

    private static IReadOnlyList<string> ExtractDuidsFromSan(X509Certificate2 cert)
    {
        var uris = SamsungCertClient.ReadSanUris(cert);
        var duids = new List<string>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        foreach (var uri in uris)
        {
            if (uri.StartsWith(SamsungCertClient.DeviceIdSanPrefix, StringComparison.Ordinal))
            {
                var duid = uri[SamsungCertClient.DeviceIdSanPrefix.Length..];
                if (duid.Length > 0 && seen.Add(duid))
                {
                    duids.Add(duid);
                }
            }
        }

        return duids;
    }

    private static bool TryVerifyReusableAuthor(
        string profileDir,
        DateTimeOffset nowUtc,
        out string passphrase,
        out ReusableAuthorInfo authorInfo)
    {
        passphrase = string.Empty;
        authorInfo = new ReusableAuthorInfo(string.Empty, null, DateTimeOffset.MinValue, DateTimeOffset.MinValue);
        try
        {
            var keyPath = Path.Combine(profileDir, KeystoreKeyFileName);
            var authorPath = Path.Combine(profileDir, AuthorP12FileName);
            if (!File.Exists(keyPath) || !File.Exists(authorPath))
            {
                return false;
            }

            var loadedPassphrase = File.ReadAllText(keyPath, Encoding.UTF8).Trim();
            if (string.IsNullOrEmpty(loadedPassphrase))
            {
                return false;
            }

            var authorBytes = File.ReadAllBytes(authorPath);
            var inspectedAuthor = InspectSinglePkcs12(authorBytes, loadedPassphrase, AuthorP12FileName);
            if (inspectedAuthor.SanDuids.Count > 0)
            {
                return false;
            }

            if (nowUtc < inspectedAuthor.NotBeforeUtc || nowUtc >= inspectedAuthor.NotAfterUtc)
            {
                return false;
            }

            passphrase = loadedPassphrase;
            authorInfo = new ReusableAuthorInfo(
                inspectedAuthor.ThumbprintSha256,
                inspectedAuthor.LeafCommonName,
                inspectedAuthor.NotBeforeUtc,
                inspectedAuthor.NotAfterUtc);
            return true;
        }
        catch
        {
            return false;
        }
    }

    private static InspectedProfileBundles InspectAndValidateProfileBundles(
        CertificateProfileMetadata metadata,
        byte[] authorP12Bytes,
        byte[] distributorP12Bytes,
        string passphrase,
        DateTimeOffset? enforceNotBeforeUtc = null,
        DateTimeOffset? enforceNotAfterUtc = null)
    {
        var author = InspectSinglePkcs12(authorP12Bytes, passphrase, AuthorP12FileName);
        var dist = InspectSinglePkcs12(distributorP12Bytes, passphrase, DistributorP12FileName);

        if (enforceNotBeforeUtc.HasValue)
        {
            if (enforceNotBeforeUtc.Value < author.NotBeforeUtc)
            {
                throw new InvalidDataException(
                    $"PKCS#12 file '{AuthorP12FileName}' is not yet valid (NotBefore {author.NotBeforeUtc:O}).");
            }

            if (enforceNotBeforeUtc.Value < dist.NotBeforeUtc)
            {
                throw new InvalidDataException(
                    $"PKCS#12 file '{DistributorP12FileName}' is not yet valid (NotBefore {dist.NotBeforeUtc:O}).");
            }
        }

        if (enforceNotAfterUtc.HasValue)
        {
            if (enforceNotAfterUtc.Value >= author.NotAfterUtc)
            {
                throw new InvalidDataException(
                    $"PKCS#12 file '{AuthorP12FileName}' is already expired (NotAfter {author.NotAfterUtc:O}).");
            }

            if (enforceNotAfterUtc.Value >= dist.NotAfterUtc)
            {
                throw new InvalidDataException(
                    $"PKCS#12 file '{DistributorP12FileName}' is already expired (NotAfter {dist.NotAfterUtc:O}).");
            }
        }

        if (string.Equals(author.ThumbprintSha256, dist.ThumbprintSha256, StringComparison.OrdinalIgnoreCase))
        {
            throw new InvalidDataException("author.p12 and distributor.p12 must not contain the same leaf certificate.");
        }

        if (author.SanDuids.Count > 0)
        {
            throw new InvalidDataException("author.p12 contains distributor deviceid SAN entries; certificate roles appear swapped.");
        }

        if (!dist.HasPackageIdSan || dist.SanDuids.Count == 0)
        {
            throw new InvalidDataException(
                "distributor.p12 leaf certificate is missing required URN:tizen:packageid= / URN:tizen:deviceid= SAN entries.");
        }

        // Verify metadata.AuthorThumbprintSha256 matches actual author leaf when supplied.
        if (!string.IsNullOrWhiteSpace(metadata.AuthorThumbprintSha256) &&
            !string.Equals(metadata.AuthorThumbprintSha256, author.ThumbprintSha256, StringComparison.OrdinalIgnoreCase))
        {
            throw new InvalidDataException(
                "profile.json authorThumbprintSha256 does not match author.p12 leaf certificate.");
        }

        // Verify every DUID claimed in profile.json is actually present in distributor.p12 SANs.
        var sanSet = new HashSet<string>(dist.SanDuids, StringComparer.Ordinal);
        foreach (var claimedDuid in metadata.Duids)
        {
            if (!sanSet.Contains(claimedDuid))
            {
                throw new InvalidDataException(
                    $"profile.json claims DUID '{claimedDuid}' which is absent from distributor.p12 SAN entries.");
            }
        }

        return new InspectedProfileBundles(
            AuthorThumbprintSha256: author.ThumbprintSha256,
            AuthorNotBeforeUtc: author.NotBeforeUtc,
            AuthorNotAfterUtc: author.NotAfterUtc,
            DistributorNotBeforeUtc: dist.NotBeforeUtc,
            DistributorNotAfterUtc: dist.NotAfterUtc,
            DistributorDuids: dist.SanDuids);
    }

    private sealed record SinglePkcs12Info(
        string ThumbprintSha256,
        string? LeafCommonName,
        DateTimeOffset NotBeforeUtc,
        DateTimeOffset NotAfterUtc,
        bool HasPackageIdSan,
        IReadOnlyList<string> SanDuids);

    private static SinglePkcs12Info InspectSinglePkcs12(byte[] p12Bytes, string passphrase, string label)
    {
        if (p12Bytes.Length == 0)
        {
            throw new InvalidDataException($"PKCS#12 file '{label}' is empty.");
        }

        var collection = new X509Certificate2Collection();
        try
        {
            collection.Import(p12Bytes, passphrase, X509KeyStorageFlags.EphemeralKeySet);
            var certs = collection.OfType<X509Certificate2>().ToList();
            var leaf = certs.FirstOrDefault(c => c.HasPrivateKey);
            if (leaf is null)
            {
                throw new InvalidDataException($"PKCS#12 file '{label}' does not contain a certificate with a signing key.");
            }

            using var rsaKey = leaf.GetRSAPrivateKey();
            if (rsaKey is null)
            {
                throw new InvalidDataException($"PKCS#12 file '{label}' leaf certificate does not contain an RSA key.");
            }

            X509BasicConstraintsExtension? leafBc = leaf.Extensions
                .OfType<X509BasicConstraintsExtension>()
                .FirstOrDefault();
            if (leafBc is not null && leafBc.CertificateAuthority)
            {
                throw new InvalidDataException(
                    $"PKCS#12 file '{label}' leaf signing certificate must not be a CA certificate (BasicConstraints CA=true).");
            }

            X509KeyUsageExtension? leafKu = leaf.Extensions
                .OfType<X509KeyUsageExtension>()
                .FirstOrDefault();
            if (leafKu is not null && (leafKu.KeyUsages & X509KeyUsageFlags.DigitalSignature) == 0)
            {
                throw new InvalidDataException($"PKCS#12 file '{label}' leaf certificate KeyUsage does not permit DigitalSignature.");
            }

            var caCerts = certs.Where(c => !ReferenceEquals(c, leaf) && !c.RawData.SequenceEqual(leaf.RawData)).ToList();
            if (caCerts.Count == 0)
            {
                throw new InvalidDataException($"PKCS#12 file '{label}' is missing its issuer CA certificate.");
            }

            var orderedChain = VerifyBundledCertificateChain(label, leaf, caCerts);

            DateTimeOffset effectiveNotBefore = ToUtcOffset(leaf.NotBefore);
            DateTimeOffset effectiveNotAfter = ToUtcOffset(leaf.NotAfter);
            foreach (X509Certificate2 chainCert in orderedChain)
            {
                DateTimeOffset nb = ToUtcOffset(chainCert.NotBefore);
                DateTimeOffset na = ToUtcOffset(chainCert.NotAfter);
                if (nb > effectiveNotBefore) effectiveNotBefore = nb;
                if (na < effectiveNotAfter) effectiveNotAfter = na;
            }

            var uris = SamsungCertClient.ReadSanUris(leaf);
            bool hasPackageId = uris.Any(u => string.Equals(u, SamsungCertClient.PackageIdSanValue, StringComparison.Ordinal));
            var duids = ExtractDuidsFromSan(leaf);

            return new SinglePkcs12Info(
                ThumbprintSha256: leaf.GetCertHashString(HashAlgorithmName.SHA256).ToUpperInvariant(),
                LeafCommonName: leaf.GetNameInfo(X509NameType.SimpleName, forIssuer: false),
                NotBeforeUtc: effectiveNotBefore,
                NotAfterUtc: effectiveNotAfter,
                HasPackageIdSan: hasPackageId,
                SanDuids: duids);
        }
        catch (CryptographicException ex)
        {
            throw new InvalidDataException($"PKCS#12 file '{label}' could not be decrypted or parsed.", ex);
        }
        finally
        {
            foreach (var cert in collection)
            {
                cert.Dispose();
            }
        }
    }

    private static List<X509Certificate2> VerifyBundledCertificateChain(
        string label,
        X509Certificate2 leafCert,
        IReadOnlyList<X509Certificate2> caCerts)
    {
        using var chain = new X509Chain();
        chain.ChainPolicy.RevocationMode = X509RevocationMode.NoCheck;
        chain.ChainPolicy.TrustMode = X509ChainTrustMode.CustomRootTrust;
        // Validity time window is evaluated separately by EvaluateStatus (which accepts a caller clock);
        // structural/cryptographic chain verification must still reject forged/mismatched issuers and non-CA certs.
        chain.ChainPolicy.VerificationFlags = X509VerificationFlags.IgnoreNotTimeValid;
        chain.ChainPolicy.DisableCertificateDownloads = true;

        foreach (X509Certificate2 ca in caCerts)
        {
            chain.ChainPolicy.CustomTrustStore.Add(ca);
            chain.ChainPolicy.ExtraStore.Add(ca);
        }

        bool valid = chain.Build(leafCert);
        if (!valid && !IsValidBundledIntermediateChain(chain, caCerts))
        {
            string statusSummary = string.Join(
                "; ",
                chain.ChainStatus.Select(s => $"{s.Status}: {s.StatusInformation.Trim()}"));
            throw new InvalidDataException($"PKCS#12 file '{label}' certificate chain verification failed ({statusSummary}).");
        }

        if (chain.ChainElements.Count < 2)
        {
            throw new InvalidDataException($"PKCS#12 file '{label}' leaf certificate did not chain to an included CA certificate.");
        }

        // Independently enforce CA BasicConstraints, KeyCertSign KeyUsage, and RFC 5280 cryptographic signatures.
        var ordered = new List<X509Certificate2>(chain.ChainElements.Count);
        for (int i = 0; i < chain.ChainElements.Count; i++)
        {
            X509Certificate2 cert = chain.ChainElements[i].Certificate;
            ordered.Add(cert);

            if (i > 0)
            {
                X509BasicConstraintsExtension? bc = cert.Extensions
                    .OfType<X509BasicConstraintsExtension>()
                    .FirstOrDefault();
                if (bc is null || !bc.CertificateAuthority)
                {
                    throw new InvalidDataException($"PKCS#12 file '{label}' issuer certificate lacks CA BasicConstraints.");
                }

                X509KeyUsageExtension? caKu = cert.Extensions
                    .OfType<X509KeyUsageExtension>()
                    .FirstOrDefault();
                if (caKu is not null && (caKu.KeyUsages & X509KeyUsageFlags.KeyCertSign) == 0)
                {
                    throw new InvalidDataException($"PKCS#12 file '{label}' issuer certificate KeyUsage does not permit KeyCertSign.");
                }
            }

            if (i < chain.ChainElements.Count - 1)
            {
                X509Certificate2 issuer = chain.ChainElements[i + 1].Certificate;
                if (!VerifyCertificateSignature(cert, issuer))
                {
                    throw new InvalidDataException($"PKCS#12 file '{label}' leaf/issuer cryptographic signature verification failed.");
                }
            }
        }

        return ordered;
    }

    private static bool IsValidBundledIntermediateChain(
        X509Chain chain,
        IReadOnlyList<X509Certificate2> caCerts)
    {
        if (chain.ChainElements.Count < 2 || chain.ChainStatus.Length == 0)
        {
            return false;
        }

        foreach (X509ChainStatus status in chain.ChainStatus)
        {
            if (status.Status != X509ChainStatusFlags.PartialChain &&
                status.Status != X509ChainStatusFlags.NotTimeValid)
            {
                return false;
            }
        }

        X509Certificate2 topCert = chain.ChainElements[chain.ChainElements.Count - 1].Certificate;
        if (!caCerts.Any(ca => ca.RawData.SequenceEqual(topCert.RawData)))
        {
            return false;
        }

        // Only non-self-signed intermediate CA bundles (e.g. Samsung VD CAs) may carry PartialChain.
        if (topCert.IssuerName.RawData.SequenceEqual(topCert.SubjectName.RawData))
        {
            return false;
        }

        for (int i = 0; i < chain.ChainElements.Count; i++)
        {
            bool isTop = i == chain.ChainElements.Count - 1;
            foreach (X509ChainStatus elemStatus in chain.ChainElements[i].ChainElementStatus)
            {
                if (elemStatus.Status == X509ChainStatusFlags.NotTimeValid)
                {
                    continue;
                }

                if (!isTop || elemStatus.Status != X509ChainStatusFlags.PartialChain)
                {
                    return false;
                }
            }
        }

        return true;
    }

    private static bool VerifyCertificateSignature(X509Certificate2 child, X509Certificate2 issuer)
    {
        if (!child.IssuerName.RawData.SequenceEqual(issuer.SubjectName.RawData))
        {
            return false;
        }

        try
        {
            var reader = new AsnReader(child.RawData, AsnEncodingRules.DER);
            AsnReader certSeq = reader.ReadSequence();
            ReadOnlyMemory<byte> tbsCert = certSeq.ReadEncodedValue();
            AsnReader algSeq = certSeq.ReadSequence();
            string algOid = algSeq.ReadObjectIdentifier();
            byte[] signature = certSeq.ReadBitString(out int unusedBits);
            if (unusedBits != 0)
            {
                return false;
            }

            switch (algOid)
            {
                case "1.2.840.113549.1.1.11": // sha256WithRSAEncryption
                    using (RSA? rsa256 = issuer.GetRSAPublicKey())
                        return rsa256 is not null && rsa256.VerifyData(tbsCert.Span, signature, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
                case "1.2.840.113549.1.1.12": // sha384WithRSAEncryption
                    using (RSA? rsa384 = issuer.GetRSAPublicKey())
                        return rsa384 is not null && rsa384.VerifyData(tbsCert.Span, signature, HashAlgorithmName.SHA384, RSASignaturePadding.Pkcs1);
                case "1.2.840.113549.1.1.13": // sha512WithRSAEncryption
                    using (RSA? rsa512 = issuer.GetRSAPublicKey())
                        return rsa512 is not null && rsa512.VerifyData(tbsCert.Span, signature, HashAlgorithmName.SHA512, RSASignaturePadding.Pkcs1);
                case "1.2.840.113549.1.1.5": // sha1WithRSAEncryption
                    using (RSA? rsa1 = issuer.GetRSAPublicKey())
                        return rsa1 is not null && rsa1.VerifyData(tbsCert.Span, signature, HashAlgorithmName.SHA1, RSASignaturePadding.Pkcs1);
                case "1.2.840.10045.4.3.2": // ecdsa-with-SHA256
                    using (ECDsa? ec256 = issuer.GetECDsaPublicKey())
                        return ec256 is not null && ec256.VerifyData(tbsCert.Span, signature, HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence);
                case "1.2.840.10045.4.3.3": // ecdsa-with-SHA384
                    using (ECDsa? ec384 = issuer.GetECDsaPublicKey())
                        return ec384 is not null && ec384.VerifyData(tbsCert.Span, signature, HashAlgorithmName.SHA384, DSASignatureFormat.Rfc3279DerSequence);
                case "1.2.840.10045.4.3.4": // ecdsa-with-SHA512
                    using (ECDsa? ec512 = issuer.GetECDsaPublicKey())
                        return ec512 is not null && ec512.VerifyData(tbsCert.Span, signature, HashAlgorithmName.SHA512, DSASignatureFormat.Rfc3279DerSequence);
                default:
                    return false;
            }
        }
        catch (Exception ex) when (ex is AsnContentException or CryptographicException)
        {
            return false;
        }
    }

    private IDisposable AcquireProfileLockSync(string safeName)
    {
        EnsureRestrictedDirectory(DataDir);
        EnsureRestrictedDirectory(ProfilesRootDir);
        string lockPath = Path.Combine(ProfilesRootDir, $".{safeName}.lock");
        SemaphoreSlim gate = ProcessLocks.GetOrAdd(lockPath, static _ => new SemaphoreSlim(1, 1));
        if (!gate.Wait(ProfileLockTimeout))
        {
            throw new TimeoutException($"Timed out waiting for certificate profile lock '{safeName}'.");
        }

        try
        {
            FileStream fileLock = AcquireExclusiveLockFileSync(lockPath, ProfileLockTimeout);
            return new ProfileLockHandle(gate, fileLock);
        }
        catch
        {
            gate.Release();
            throw;
        }
    }

    private async Task<IDisposable> AcquireProfileLockAsync(string safeName, CancellationToken ct)
    {
        EnsureRestrictedDirectory(DataDir);
        EnsureRestrictedDirectory(ProfilesRootDir);
        string lockPath = Path.Combine(ProfilesRootDir, $".{safeName}.lock");
        SemaphoreSlim gate = ProcessLocks.GetOrAdd(lockPath, static _ => new SemaphoreSlim(1, 1));
        if (!await gate.WaitAsync(ProfileLockTimeout, ct).ConfigureAwait(false))
        {
            throw new TimeoutException($"Timed out waiting for certificate profile lock '{safeName}'.");
        }

        try
        {
            FileStream fileLock = await AcquireExclusiveLockFileAsync(lockPath, ProfileLockTimeout, ct).ConfigureAwait(false);
            return new ProfileLockHandle(gate, fileLock);
        }
        catch
        {
            gate.Release();
            throw;
        }
    }

    private static FileStream AcquireExclusiveLockFileSync(string lockPath, TimeSpan timeout)
    {
        DateTimeOffset deadline = DateTimeOffset.UtcNow + timeout;
        while (true)
        {
            try
            {
                return OpenExclusiveLockStream(lockPath);
            }
            catch (IOException) when (DateTimeOffset.UtcNow < deadline)
            {
                Thread.Sleep(25);
            }
        }
    }

    private static async Task<FileStream> AcquireExclusiveLockFileAsync(string lockPath, TimeSpan timeout, CancellationToken ct)
    {
        DateTimeOffset deadline = DateTimeOffset.UtcNow + timeout;
        while (true)
        {
            ct.ThrowIfCancellationRequested();
            try
            {
                return OpenExclusiveLockStream(lockPath);
            }
            catch (IOException) when (DateTimeOffset.UtcNow < deadline)
            {
                await Task.Delay(25, ct).ConfigureAwait(false);
            }
        }
    }

    private static FileStream OpenExclusiveLockStream(string lockPath)
    {
        if (!OperatingSystem.IsWindows())
        {
            return new FileStream(lockPath, new FileStreamOptions
            {
                Mode = FileMode.OpenOrCreate,
                Access = FileAccess.ReadWrite,
                Share = FileShare.None,
                UnixCreateMode = UnixFileMode.UserRead | UnixFileMode.UserWrite
            });
        }

        return new FileStream(lockPath, FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.None);
    }

    private sealed class ProfileLockHandle(SemaphoreSlim gate, FileStream fileLock) : IDisposable
    {
        private int _disposed;

        public void Dispose()
        {
            if (Interlocked.Exchange(ref _disposed, 1) != 0)
            {
                return;
            }

            try { fileLock.Dispose(); } catch { }
            gate.Release();
        }
    }

    private static CertificateProfileMetadata ParseMetadataJson(string jsonText)
    {
        try
        {
            var metadata = JsonSerializer.Deserialize<CertificateProfileMetadata>(jsonText, JsonOptions);
            if (metadata is null)
            {
                throw new InvalidDataException("profile.json deserialized to null.");
            }

            return metadata;
        }
        catch (JsonException ex)
        {
            throw new InvalidDataException("profile.json is malformed.", ex);
        }
    }

    private static void ValidateMetadata(CertificateProfileMetadata metadata, string safeName)
    {
        if (!string.Equals(metadata.Name.Trim(), safeName, StringComparison.Ordinal))
        {
            throw new InvalidDataException($"Profile name '{metadata.Name}' does not match '{safeName}'.");
        }

        if (string.IsNullOrWhiteSpace(metadata.AuthorName))
        {
            throw new InvalidDataException("Profile metadata is missing authorName.");
        }

        if (string.IsNullOrWhiteSpace(metadata.Email))
        {
            throw new InvalidDataException("Profile metadata is missing email.");
        }

        if (metadata.Duids is null || metadata.Duids.Count == 0)
        {
            throw new InvalidDataException("Profile metadata must contain at least one DUID.");
        }

        SamsungCertClient.ValidateDuids(metadata.Duids);
    }

    private static void ValidateSafeBackupEntry(ZipArchiveEntry entry)
    {
        var name = entry.FullName;
        if (string.IsNullOrWhiteSpace(name) ||
            name.Contains('\0', StringComparison.Ordinal) ||
            name.Contains('\\', StringComparison.Ordinal) ||
            name.Contains(':', StringComparison.Ordinal) ||
            name.StartsWith('/') ||
            name.EndsWith('/'))
        {
            throw new InvalidDataException($"Backup zip contains unsafe entry path '{name}'.");
        }

        // Reject Unix symlinks.
        if (((entry.ExternalAttributes >> 16) & 0xF000) == 0xA000)
        {
            throw new InvalidDataException($"Backup zip contains disallowed symlink entry '{name}'.");
        }

        foreach (var segment in name.Split('/'))
        {
            if (segment is ".." or "." or "")
            {
                throw new InvalidDataException($"Backup zip contains path traversal entry '{name}'.");
            }
        }
    }

    private static byte[] ReadBoundedEntry(ZipArchiveEntry entry, ref long totalUncompressed, long maxTotalBytes)
    {
        if (entry.Length < 0 || totalUncompressed + entry.Length > maxTotalBytes)
        {
            throw new InvalidDataException(
                $"Backup zip uncompressed contents exceed maximum allowed size ({maxTotalBytes} bytes).");
        }

        using var stream = entry.Open();
        using var ms = new MemoryStream();
        var buffer = new byte[8192];
        while (true)
        {
            var read = stream.Read(buffer, 0, buffer.Length);
            if (read == 0)
            {
                break;
            }

            totalUncompressed += read;
            if (totalUncompressed > maxTotalBytes)
            {
                throw new InvalidDataException(
                    $"Backup zip uncompressed contents exceed maximum allowed size ({maxTotalBytes} bytes).");
            }

            ms.Write(buffer, 0, read);
        }

        return ms.ToArray();
    }

    private static void WriteZipEntry(ZipArchive archive, string entryName, byte[] payload)
    {
        var entry = archive.CreateEntry(entryName, CompressionLevel.Optimal);
        entry.ExternalAttributes = 0x8180 << 16; // Regular file, mode 0600
        using var stream = entry.Open();
        stream.Write(payload, 0, payload.Length);
    }

    private static bool AllProfileFilesExist(string profileDir)
    {
        return Directory.Exists(profileDir) &&
               File.Exists(Path.Combine(profileDir, AuthorP12FileName)) &&
               File.Exists(Path.Combine(profileDir, DistributorP12FileName)) &&
               File.Exists(Path.Combine(profileDir, KeystoreKeyFileName)) &&
               File.Exists(Path.Combine(profileDir, ProfileJsonFileName));
    }

    private static bool HasAnyProfileArtifact(string profileDir)
    {
        return Directory.Exists(profileDir) &&
               (File.Exists(Path.Combine(profileDir, AuthorP12FileName)) ||
                File.Exists(Path.Combine(profileDir, DistributorP12FileName)) ||
                File.Exists(Path.Combine(profileDir, DeviceProfileXmlFileName)) ||
                File.Exists(Path.Combine(profileDir, KeystoreKeyFileName)) ||
                File.Exists(Path.Combine(profileDir, ProfileJsonFileName)));
    }

    private static string ResolveEmail(string oauthEmail, string? fallbackEmail, string? existingEmail)
    {
        if (!string.IsNullOrWhiteSpace(oauthEmail))
        {
            return oauthEmail.Trim();
        }

        if (!string.IsNullOrWhiteSpace(fallbackEmail))
        {
            return fallbackEmail.Trim();
        }

        if (!string.IsNullOrWhiteSpace(existingEmail))
        {
            return existingEmail.Trim();
        }

        throw new ArgumentException(
            "Samsung Account email was not returned in OAuth callback and no fallback email was provided.");
    }

    private static string GeneratePassphrase()
    {
        var raw = RandomNumberGenerator.GetBytes(24);
        return Convert.ToBase64String(raw).Replace('+', '-').Replace('/', '_').TrimEnd('=');
    }

    private static DateTimeOffset ToUtcOffset(DateTime value)
    {
        return new DateTimeOffset(value.ToUniversalTime(), TimeSpan.Zero);
    }

    private static void EnsureRestrictedDirectory(string path)
    {
        Directory.CreateDirectory(path);
        if (!OperatingSystem.IsWindows())
        {
            File.SetUnixFileMode(
                path,
                UnixFileMode.UserRead | UnixFileMode.UserWrite | UnixFileMode.UserExecute);
        }
    }

    private static FileStream CreateRestrictedWriteStream(string path)
    {
        if (!OperatingSystem.IsWindows())
        {
            var options = new FileStreamOptions
            {
                Mode = FileMode.CreateNew,
                Access = FileAccess.Write,
                Share = FileShare.None,
                UnixCreateMode = UnixFileMode.UserRead | UnixFileMode.UserWrite
            };
            return new FileStream(path, options);
        }

        return new FileStream(path, FileMode.CreateNew, FileAccess.Write, FileShare.None);
    }

    private static void ApplyRestrictedFilePermissions(string path)
    {
        if (!OperatingSystem.IsWindows())
        {
            File.SetUnixFileMode(path, UnixFileMode.UserRead | UnixFileMode.UserWrite);
        }
    }

    private static void WriteRestrictedFileAtomically(string destinationPath, byte[] bytes)
    {
        var directory = Path.GetDirectoryName(destinationPath)
            ?? throw new InvalidOperationException("Destination path has no parent directory.");
        EnsureRestrictedDirectory(directory);

        var tempPath = Path.Combine(directory, $".{Path.GetFileName(destinationPath)}.tmp.{Guid.NewGuid():N}");
        try
        {
            using (var fs = CreateRestrictedWriteStream(tempPath))
            {
                fs.Write(bytes, 0, bytes.Length);
                fs.Flush();
            }

            ApplyRestrictedFilePermissions(tempPath);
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
            // Ignore best-effort cleanup errors.
        }
    }

    [GeneratedRegex("^[A-Za-z0-9_-]{1,48}$", RegexOptions.CultureInvariant)]
    private static partial Regex ProfileNameRegex();
}
