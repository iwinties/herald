using System.Diagnostics;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using Herald.TizenInstaller.Cert;
using Herald.TizenInstaller.Sdb;
using Herald.TizenInstaller.Signing;

namespace Herald.TizenInstaller.App;

public sealed record InstallOptions
{
    internal UpdateGuard? Automatic { get; init; }
    public required string TvIp { get; init; }
    public string ProfileName { get; init; } = "default";
    public string? LocalTpkPath { get; init; }
    public string ReleaseOwner { get; init; } = HeraldReleaseClient.DefaultOwner;
    public string ReleaseRepo { get; init; } = HeraldReleaseClient.DefaultRepo;
    public string? ReleaseTag { get; init; }
    public string? ExpectedSha256 { get; init; }
    public bool NoLaunch { get; init; }
    public bool ReinstallOnAuthorMismatch { get; init; }
    public bool EnableBootstrap { get; init; }
    public string? BootstrapClient { get; init; }
    public int BootstrapTtlSeconds { get; init; } = 600;
    public int SdbPort { get; init; } = SdbClient.DefaultPort;
    public int RestPort { get; init; } = TvDiscovery.DefaultRestPort;
    public int HeraldPort { get; init; } = TvDiscovery.DefaultHeraldPort;
    public TimeSpan SdbControlTimeout { get; init; } = TimeSpan.FromSeconds(10);
    public TimeSpan SdbInstallTimeout { get; init; } = TimeSpan.FromSeconds(120);
    public TimeSpan HeraldProbeTimeout { get; init; } = TimeSpan.FromSeconds(8);
    public TimeSpan HeraldProbePollInterval { get; init; } = TimeSpan.FromMilliseconds(500);
}

public sealed record InstallProgressEvent(
    DateTimeOffset TimestampUtc,
    string Stage,
    int Percent,
    string Message);

public sealed record InstallResult
{
    public required bool Success { get; init; }
    public bool PackageInstalled { get; init; }
    public string? Blocker { get; init; }
    public string? Error { get; init; }
    public string? Guidance { get; init; }
    public string? TvIp { get; init; }
    public string? Duid { get; init; }
    public string? TvPlatformVersion { get; init; }
    public string? PackageId { get; init; }
    public string? AppId { get; init; }
    public string? PackageVersion { get; init; }
    public string? PackageApiVersion { get; init; }
    public string? ReleaseTag { get; init; }
    public string? UnsignedSha256 { get; init; }
    public int? LaunchedPid { get; init; }
    public bool ReinstalledAfterAuthorMismatch { get; init; }
    public bool CertExpiringSoon { get; init; }
    public HeraldReceiverInfo? HeraldInfo { get; init; }
    public string? UpdateStatus { get; init; }
    public SdbInstallResult? SdbInstall { get; init; }
    public string? BootstrapSecret { get; init; }
    public int? BootstrapExpiresInSeconds { get; init; }
    public string? BootstrapClient { get; init; }
    public InstallDiagnostics? Diagnostics { get; init; }
}

public sealed class InstallJobState
{
    public const int MaxRetainedEvents = 256;

    private readonly object _gate = new();
    private readonly List<InstallProgressEvent> _events = new();
    private string? _oneTimeBootstrapSecret;
    private DateTimeOffset _bootstrapSecretExpiresUtc;

    public string JobId { get; }
    public string TvIp { get; }
    public string ProfileName { get; }
    public DateTimeOffset CreatedUtc { get; }
    public DateTimeOffset UpdatedUtc { get; private set; }
    public string Status { get; private set; } = "running";
    public string Stage { get; private set; } = "discover";
    public int ProgressPercent { get; private set; }
    public string? Blocker { get; private set; }
    public string? Error { get; private set; }
    public string? Guidance { get; private set; }
    public InstallResult? Result { get; private set; }

    public InstallJobState(string jobId, string tvIp, string profileName)
    {
        JobId = jobId;
        TvIp = tvIp;
        ProfileName = profileName;
        CreatedUtc = DateTimeOffset.UtcNow;
        UpdatedUtc = CreatedUtc;
    }

    public void AddEvent(string stage, int percent, string message)
    {
        lock (_gate)
        {
            var now = DateTimeOffset.UtcNow;
            Stage = stage;
            ProgressPercent = Math.Clamp(percent, 0, 100);
            UpdatedUtc = now;
            if (_events.Count >= MaxRetainedEvents)
            {
                _events.RemoveAt(0);
            }
            _events.Add(new InstallProgressEvent(now, stage, ProgressPercent, message));
        }
    }

    public void MarkCompleted(InstallResult result)
    {
        lock (_gate)
        {
            var now = DateTimeOffset.UtcNow;
            if (!string.IsNullOrEmpty(result.BootstrapSecret))
            {
                _oneTimeBootstrapSecret = result.BootstrapSecret;
                int ttlSec = Math.Clamp(result.BootstrapExpiresInSeconds ?? 600, 30, 600);
                _bootstrapSecretExpiresUtc = now.AddSeconds(ttlSec);
                Result = result with { BootstrapSecret = null };
            }
            else
            {
                _oneTimeBootstrapSecret = null;
                Result = result;
            }
            UpdatedUtc = now;
            if (result.Success)
            {
                Status = "done";
                Stage = "done";
                ProgressPercent = 100;
                Blocker = null;
                Error = null;
                Guidance = result.Guidance;
            }
            else
            {
                Status = "failed";
                Stage = "failed";
                Blocker = result.Blocker;
                Error = result.Error;
                Guidance = result.Guidance;
            }
        }
    }

    public InstallJobSnapshot CreateSnapshot(bool consumeBootstrapSecret = false)
    {
        lock (_gate)
        {
            InstallResult? snapshotResult = Result;
            if (consumeBootstrapSecret && _oneTimeBootstrapSecret is not null && snapshotResult is not null)
            {
                string? secret = DateTimeOffset.UtcNow <= _bootstrapSecretExpiresUtc
                    ? _oneTimeBootstrapSecret
                    : null;
                _oneTimeBootstrapSecret = null;
                if (secret is not null)
                {
                    snapshotResult = snapshotResult with { BootstrapSecret = secret };
                }
            }
            else if (_oneTimeBootstrapSecret is not null && DateTimeOffset.UtcNow > _bootstrapSecretExpiresUtc)
            {
                _oneTimeBootstrapSecret = null;
            }

            return new InstallJobSnapshot
            {
                JobId = JobId,
                TvIp = TvIp,
                ProfileName = ProfileName,
                CreatedUtc = CreatedUtc,
                UpdatedUtc = UpdatedUtc,
                Status = Status,
                Stage = Stage,
                ProgressPercent = ProgressPercent,
                Blocker = Blocker,
                Error = Error,
                Guidance = Guidance,
                Result = snapshotResult,
                Events = _events.ToArray()
            };
        }
    }
}

public sealed record InstallJobSnapshot
{
    public required string JobId { get; init; }
    public required string TvIp { get; init; }
    public required string ProfileName { get; init; }
    public required DateTimeOffset CreatedUtc { get; init; }
    public required DateTimeOffset UpdatedUtc { get; init; }
    public required string Status { get; init; }
    public required string Stage { get; init; }
    public required int ProgressPercent { get; init; }
    public string? Blocker { get; init; }
    public string? Error { get; init; }
    public string? Guidance { get; init; }
    public InstallResult? Result { get; init; }
    public required IReadOnlyList<InstallProgressEvent> Events { get; init; }
}

/// <summary>
/// Orchestrates the complete end-to-end Samsung Tizen sideload/update pipeline:
/// SDB probe -> certificate verification -> release fetch / local .tpk inspection ->
/// XMLDSIG sign -> independent signature self-verify -> SDB push -> install ->
/// remote temp cleanup -> launch -> verified :7979/v1/info probe.
/// </summary>
public sealed partial class InstallerWorkflow
{
    public const string BlockerNeedsCertificate = "NeedsCertificate";
    public const string BlockerNeedsDuidExpansion = "NeedsDuidExpansion";
    public const string BlockerCertExpired = "CertExpired";
    public const string BlockerTvTooOld = "TvTooOld";
    public const string BlockerAuthorCertMismatch = "AuthorCertificateMismatch";
    public const string BlockerSdbError = "SdbError";
    public const string BlockerSignatureVerificationFailed = "SignatureVerificationFailed";
    public const string BlockerInstallFailed = "InstallFailed";
    public const string BlockerLaunchRejected = "LaunchRejected";

    private const string DefaultRemoteToolDir = "/home/owner/share/tmp/sdk_tools";

    private readonly CertificateProfileStore _profileStore;
    private readonly Func<SdbAuthKey> _sdbAuthKeyProvider;
    private readonly Func<HeraldReleaseClient> _releaseClientFactory;
    private readonly Func<DateTimeOffset> _clock;

    public InstallerWorkflow(
        CertificateProfileStore profileStore,
        Func<HeraldReleaseClient>? releaseClientFactory = null,
        Func<DateTimeOffset>? clock = null)
    {
        ArgumentNullException.ThrowIfNull(profileStore);
        _profileStore = profileStore;
        _sdbAuthKeyProvider = SdbAuthKeyStore.CreateLazyProvider(profileStore.DataDir);
        _releaseClientFactory = releaseClientFactory ?? (() => new HeraldReleaseClient());
        _clock = clock ?? (() => DateTimeOffset.UtcNow);
    }

    public async Task<InstallResult> RunInstallAsync(
        InstallOptions options,
        Action<InstallProgressEvent>? onProgress = null,
        CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(options);
        if (string.IsNullOrWhiteSpace(options.TvIp))
        {
            throw new ArgumentException("Target TV IP is required.", nameof(options));
        }

        if (options.SdbPort is < 1 or > 65535)
        {
            throw new ArgumentOutOfRangeException(nameof(options), "SDB port must be between 1 and 65535.");
        }

        if (options.RestPort is < 1 or > 65535)
        {
            throw new ArgumentOutOfRangeException(nameof(options), "REST port must be between 1 and 65535.");
        }

        if (options.HeraldPort is < 1 or > 65535)
        {
            throw new ArgumentOutOfRangeException(nameof(options), "Herald port must be between 1 and 65535.");
        }

        string tvIp = options.TvIp.Trim();
        string profileName = CertificateProfileStore.ValidateProfileName(options.ProfileName);

        void Emit(string stage, int percent, string message)
        {
            onProgress?.Invoke(new InstallProgressEvent(_clock(), stage, Math.Clamp(percent, 0, 100), message));
        }

        string tempDir = CreatePrivateTempDirectory();
        string? duid = null;
        string? tvPlatformVersion = null;
        string? releaseTag = null;
        string? unsignedSha256 = null;
        TizenPackageInfo? pkgInfo = null;
        bool certExpiringSoon = false;

        try
        {
            Emit("discover", 5, $"Targeting Samsung TV at {tvIp}:{options.SdbPort}.");

            // 1. Connect via SDB and inspect TV capabilities, DUID, and Tizen OS version.
            Emit("sdb_probe", 10, $"Connecting to TV SDB daemon at {tvIp}:{options.SdbPort}...");
            await using var sdb = new SdbClient(
                tvIp,
                options.SdbPort,
                controlTimeout: options.SdbControlTimeout,
                installTimeout: options.SdbInstallTimeout,
                authKeyProvider: _sdbAuthKeyProvider);

            SdbCapabilities caps;
            try
            {
                await sdb.ConnectAsync(ct).ConfigureAwait(false);
                caps = await sdb.GetCapabilitiesAsync(ct).ConfigureAwait(false);
                duid = !string.IsNullOrWhiteSpace(caps.Duid)
                    ? caps.Duid.Trim()
                    : await sdb.GetDuidAsync(ct).ConfigureAwait(false);
                tvPlatformVersion = string.IsNullOrWhiteSpace(caps.PlatformVersion)
                    ? null
                    : caps.PlatformVersion.Trim();
            }
            catch (Exception ex) when (ex is SdbException or IOException or InvalidDataException)
            {
                Emit("failed", 10, $"SDB connection failed: {ex.Message}");
                return new InstallResult
                {
                    Success = false,
                    Blocker = BlockerSdbError,
                    Error = ex.Message,
                    Guidance = "Confirm Developer Mode is ON on the TV, Host PC IP matches this machine's LAN IP, and the TV was fully rebooted (hold Power 5 seconds).",
                    TvIp = tvIp
                };
            }

            Emit(
                "sdb_probe",
                18,
                $"Connected to {caps.ModelName ?? tvIp} (Tizen {tvPlatformVersion ?? "unknown"}, DUID {duid}).");

            if (options.Automatic is { } check && (duid != check.Target.Duid || !check.StillEnabled() ||
                !HeraldReleaseClient.TryNormalizePlatformVersion(tvPlatformVersion, out string normalizedPlatform) ||
                !Version.TryParse(normalizedPlatform, out var platform) || platform.Major < 4 ||
                AutomaticUpdates.Candidate(check.Release, tvPlatformVersion!) != check.Candidate))
                throw new InvalidDataException("TV or enrollment changed during update.");

            // 2. Check certificate profile covers this TV DUID and is not expired.
            Emit("cert_check", 24, $"Checking Samsung certificate profile '{profileName}' for DUID {duid}...");
            CertificateProfileStatus certStatus = _profileStore.EvaluateStatus(profileName, duid, _clock());
            CertificateProfileMetadata? profileMeta = _profileStore.Load(profileName);

            if (certStatus == CertificateProfileStatus.MissingFiles || profileMeta is null)
            {
                string msg = $"Certificate profile '{profileName}' has not been created yet.";
                Emit("failed", 24, msg);
                return new InstallResult
                {
                    Success = false,
                    Blocker = BlockerNeedsCertificate,
                    Error = msg,
                    Guidance = "Sign in with your Samsung Account to mint an Author and Distributor certificate for this TV.",
                    TvIp = tvIp,
                    Duid = duid,
                    TvPlatformVersion = tvPlatformVersion
                };
            }

            if (certStatus == CertificateProfileStatus.Expired)
            {
                string msg = $"Certificate profile '{profileName}' has expired and must be renewed.";
                Emit("failed", 24, msg);
                return new InstallResult
                {
                    Success = false,
                    Blocker = BlockerCertExpired,
                    Error = msg,
                    Guidance = "Sign in with your Samsung Account to renew your Samsung certificate profile.",
                    TvIp = tvIp,
                    Duid = duid,
                    TvPlatformVersion = tvPlatformVersion
                };
            }

            if (certStatus == CertificateProfileStatus.MissingDuid)
            {
                string msg = $"Certificate profile '{profileName}' covers {profileMeta.Duids.Count}/{SamsungCertClient.MaxDuids} TVs and does not yet include DUID '{duid}'.";
                Emit("failed", 24, msg);
                return new InstallResult
                {
                    Success = false,
                    Blocker = BlockerNeedsDuidExpansion,
                    Error = msg,
                    Guidance = "Sign in with your Samsung Account to expand the Distributor certificate with this TV's DUID (existing Author certificate is preserved).",
                    TvIp = tvIp,
                    Duid = duid,
                    TvPlatformVersion = tvPlatformVersion
                };
            }

            if (certStatus == CertificateProfileStatus.ExpiringSoon)
            {
                certExpiringSoon = true;
                Emit("cert_check", 28, $"Certificate profile '{profileName}' is valid for {duid} (expires within 30 days — consider renewing soon).");
            }
            else
            {
                Emit("cert_check", 28, $"Certificate profile '{profileName}' is valid and covers DUID {duid}.");
            }

            // 3. Resolve unsigned .tpk/.wgt (immutable local snapshot + optional SHA-256 check, or verified GitHub Release).
            string unsignedPath;
            if (!string.IsNullOrWhiteSpace(options.LocalTpkPath))
            {
                string sourcePath = Path.GetFullPath(options.LocalTpkPath);
                if (!File.Exists(sourcePath))
                {
                    throw new FileNotFoundException($"Unsigned package file not found: '{sourcePath}'.", sourcePath);
                }

                string snapshotPath = Path.Combine(tempDir, "unsigned-local.tpk");
                unsignedSha256 = await CopyAndHashFileAsync(sourcePath, snapshotPath, TizenPackageInspector.MaxUncompressedBytes, ct)
                    .ConfigureAwait(false);

                if (options.ExpectedSha256 is not null)
                {
                    string expectedHex = NormalizeSha256Hex(options.ExpectedSha256);
                    if (!CryptographicOperations.FixedTimeEquals(
                        Convert.FromHexString(unsignedSha256),
                        Convert.FromHexString(expectedHex)))
                    {
                        throw new InvalidDataException(
                            $"Local package SHA-256 mismatch for '{Path.GetFileName(sourcePath)}': expected {expectedHex}, actual {unsignedSha256}.");
                    }
                }

                unsignedPath = snapshotPath;
                Emit("release_fetch", 38, $"Verified local package '{Path.GetFileName(sourcePath)}' (SHA-256 {unsignedSha256[..16]}...).");
            }
            else
            {
                Emit(
                    "release_fetch",
                    32,
                    $"Querying GitHub releases for {options.ReleaseOwner}/{options.ReleaseRepo}" +
                    (string.IsNullOrWhiteSpace(options.ReleaseTag) ? " (latest)..." : $" ({options.ReleaseTag})..."));

                using HeraldReleaseClient releaseClient = _releaseClientFactory();
                HeraldTizenReleaseInfo release = options.Automatic?.Release ?? await releaseClient
                    .FetchLatestTizenReleaseAsync(
                        options.ReleaseOwner,
                        options.ReleaseRepo,
                        options.ReleaseTag,
                        ct,
                        targetTvPlatformVersion: tvPlatformVersion)
                    .ConfigureAwait(false);
                releaseTag = release.TagName;

                string? normalizedReleaseSha = options.ExpectedSha256 is not null
                    ? NormalizeSha256Hex(options.ExpectedSha256)
                    : null;
                string variantNote = HeraldReleaseClient.IsTizen40AssetName(release.AssetName)
                    ? "Tizen 4.0-8.x"
                    : "Tizen 9.0+";
                Emit("release_fetch", 36, $"Downloading {release.AssetName} ({release.TagName}, {variantNote}) with SHA-256 verification...");
                string downloadDest = Path.Combine(tempDir, "unsigned.tpk");
                unsignedSha256 = await releaseClient.DownloadVerifiedTpkAsync(
                    release,
                    downloadDest,
                    normalizedReleaseSha,
                    onProgress: (downloaded, total) =>
                    {
                        if (total is > 0)
                        {
                            int pct = 36 + (int)Math.Min(12, downloaded * 12 / total.Value);
                            Emit("release_fetch", pct, $"Downloaded {downloaded:N0}/{total.Value:N0} bytes...");
                        }
                    },
                    ct: ct).ConfigureAwait(false);
                unsignedPath = downloadDest;
                Emit("release_fetch", 48, $"Verified {release.AssetName} SHA-256 ({unsignedSha256[..16]}...).");
            }

            // 4. Inspect package metadata and verify TV Tizen OS compatibility.
            pkgInfo = TizenPackageInspector.InspectArchive(unsignedPath);
            TvVersionCompatibility compat = TizenPackageInspector.CheckTvVersionCompatibility(
                tvPlatformVersion,
                pkgInfo.ApiVersion);
            if (compat == TvVersionCompatibility.TvTooOld)
            {
                string msg = $"Package '{pkgInfo.PackageId}' v{pkgInfo.Version} requires Tizen {pkgInfo.ApiVersion}, but this TV reports Tizen {tvPlatformVersion}.";
                Emit("failed", 50, msg);
                return new InstallResult
                {
                    Success = false,
                    Blocker = BlockerTvTooOld,
                    Error = msg,
                    Guidance = "Open TV Settings -> Support -> Software Update to check for a newer Tizen OS version.",
                    TvIp = tvIp,
                    Duid = duid,
                    TvPlatformVersion = tvPlatformVersion,
                    PackageId = pkgInfo.PackageId,
                    AppId = pkgInfo.AppId,
                    PackageVersion = pkgInfo.Version,
                    PackageApiVersion = pkgInfo.ApiVersion,
                    ReleaseTag = releaseTag,
                    UnsignedSha256 = unsignedSha256,
                    CertExpiringSoon = certExpiringSoon
                };
            }

            if (options.Automatic is { } guard && (pkgInfo.AppId != CliCommandRouter.DefaultAppId ||
                pkgInfo.PackageId != CliCommandRouter.DefaultPackageId || pkgInfo.Version != guard.Candidate ||
                pkgInfo.PackageType != TizenPackageKind.Tpk || compat != TvVersionCompatibility.Compatible ||
                pkgInfo.ApiVersion != (HeraldReleaseClient.PrefersTizen40Package(tvPlatformVersion) ? "4.0" : "9.0")))
                throw new InvalidDataException("Unexpected application, version or TV target.");

            // 5. Sign package locally with profile's Author + Distributor PKCS#12 certificates.
            string? bootstrapSecret = null;
            string? normalizedBootstrapClient = null;
            int? bootstrapTtlSeconds = null;
            Dictionary<string, byte[]>? extraPackageEntries = null;
            if (options.EnableBootstrap)
            {
                int ttl = options.BootstrapTtlSeconds;
                if (ttl < 30 || ttl > 600)
                {
                    throw new ArgumentOutOfRangeException(nameof(options), "BootstrapTtlSeconds must be between 30 and 600.");
                }
                if (options.BootstrapClient is not null)
                {
                    string trimmed = options.BootstrapClient.Trim();
                    if (trimmed.Length == 0 || trimmed.EnumerateRunes().Count() > 64)
                    {
                        throw new ArgumentException("BootstrapClient must be 1..64 Unicode code points when supplied.", nameof(options));
                    }
                    normalizedBootstrapClient = trimmed;
                }

                (bootstrapSecret, byte[] manifestBytes) = CreateSignedBootstrapManifest(ttl, normalizedBootstrapClient, _clock());
                bootstrapTtlSeconds = ttl;
                extraPackageEntries = new Dictionary<string, byte[]>(StringComparer.Ordinal)
                {
                    ["res/bootstrap.json"] = manifestBytes
                };
            }

            Emit("sign", 55, options.EnableBootstrap
                ? $"Signing {pkgInfo.PackageId} v{pkgInfo.Version} ({pkgInfo.PackageExtension}) with one-time bootstrap hash and profile '{profileName}'..."
                : $"Signing {pkgInfo.PackageId} v{pkgInfo.Version} ({pkgInfo.PackageExtension}) with profile '{profileName}'...");
            string signedPath = Path.Combine(tempDir, $"herald-signed.{pkgInfo.PackageExtension}");
            string passphrase = _profileStore.ReadPassphrase(profileName);
            string authorP12 = _profileStore.GetAuthorP12Path(profileName);
            string distributorP12 = _profileStore.GetDistributorP12Path(profileName);

            TizenXmlDsigSigner.SignPackage(
                unsignedPath,
                signedPath,
                authorP12,
                passphrase,
                distributorP12,
                passphrase,
                extraPackageEntries);

            // 6. Independently verify the signed archive BEFORE sending a single byte to the TV.
            Emit("verify_sig", 62, $"Verifying XMLDSIG author/distributor signatures and DUID {duid} coverage...");
            TizenSignatureVerificationResult sigCheck = TizenSignatureVerifier.VerifyPackage(signedPath, expectedDuid: duid);
            if (!sigCheck.IsValid || !sigCheck.CoversExpectedDuid)
            {
                string joined = string.Join("; ", sigCheck.Errors);
                string msg = $"Signed package failed local self-verification: {joined}";
                Emit("failed", 62, msg);
                return new InstallResult
                {
                    Success = false,
                    Blocker = BlockerSignatureVerificationFailed,
                    Error = msg,
                    Guidance = "Re-provision your Samsung certificate profile for this TV DUID and retry.",
                    TvIp = tvIp,
                    Duid = duid,
                    TvPlatformVersion = tvPlatformVersion,
                    PackageId = pkgInfo.PackageId,
                    AppId = pkgInfo.AppId,
                    PackageVersion = pkgInfo.Version,
                    PackageApiVersion = pkgInfo.ApiVersion,
                    ReleaseTag = releaseTag,
                    UnsignedSha256 = unsignedSha256,
                    CertExpiringSoon = certExpiringSoon
                };
            }

            Emit("verify_sig", 66, $"Verified {sigCheck.VerifiedPayloadEntryCount} payload entries and DUID coverage.");

            if (options.Automatic is { } update)
            {
                // The live receiver on the enrolled TV must still be the one we checked.
                var probe = await TvDiscovery.ProbeHostAsync(
                    tvIp,
                    options.RestPort,
                    options.HeraldPort,
                    options.SdbPort,
                    probeSdb: false,
                    localLanAddresses: null,
                    requiredApiVersion: null,
                    ct: ct,
                    sdbAuthKeyProvider: _sdbAuthKeyProvider).ConfigureAwait(false);
                if (probe.HeraldInfo is not { Edition: "tizen" } current ||
                    current.CertSha256 != update.Target.Pin || current.Version != update.InstalledVersion ||
                    !update.StillEnabled())
                    throw new InvalidDataException("Receiver or enrollment changed before upload.");
                if (update.WaitWhileBusy && current.Busy == true) throw new TvShowingException();
            }

            // 7. Push device-profile.xml for Tizen <= 4.0 TVs ("Permit to install applications"), then push signed package and install.
            string remoteDir = ResolveRemoteTempDir(caps.SdkToolPath);
            string remotePath = $"{remoteDir}/herald-install-{Guid.NewGuid():N}.{pkgInfo.PackageExtension}";

            string? deviceProfilePath = null;
            if (RequiresDeviceProfileXml(tvPlatformVersion))
            {
                string candidate = _profileStore.GetDeviceProfileXmlPath(profileName);
                if (!File.Exists(candidate))
                {
                    string msg = $"Tizen {tvPlatformVersion} TVs require a Samsung-signed device-profile.xml (Permit to install applications), which is missing from certificate profile '{profileName}'.";
                    Emit("failed", 68, msg);
                    return new InstallResult
                    {
                        Success = false,
                        Blocker = BlockerNeedsCertificate,
                        Error = msg,
                        Guidance = "Sign in with your Samsung Account to refresh your certificate profile so device-profile.xml is fetched alongside distributor.p12 (your existing Author certificate is preserved).",
                        TvIp = tvIp,
                        Duid = duid,
                        TvPlatformVersion = tvPlatformVersion,
                        PackageId = pkgInfo.PackageId,
                        AppId = pkgInfo.AppId,
                        PackageVersion = pkgInfo.Version,
                        PackageApiVersion = pkgInfo.ApiVersion,
                        ReleaseTag = releaseTag,
                        UnsignedSha256 = unsignedSha256,
                        CertExpiringSoon = certExpiringSoon
                    };
                }

                deviceProfilePath = candidate;
            }

            SdbInstallResult installResult;
            bool reinstalledOnMismatch = false;
            bool pushStarted = false;

            try
            {
                if (deviceProfilePath is not null)
                {
                    string remoteProfilePath = $"{remoteDir}/{CertificateProfileStore.DeviceProfileXmlFileName}";
                    Emit("sdb_push", 68, $"Uploading device-profile.xml (Permit to install applications) for Tizen {tvPlatformVersion} to {tvIp}:{remoteProfilePath}...");
                    await sdb.PushFileAsync(deviceProfilePath, remoteProfilePath, cancellationToken: ct)
                        .ConfigureAwait(false);
                }

                Emit("sdb_push", 70, $"Uploading signed package to {tvIp}:{remotePath}...");
                pushStarted = true;
                await sdb.PushFileAsync(
                    signedPath,
                    remotePath,
                    onProgress: (sent, total) =>
                    {
                        if (total > 0)
                        {
                            int pct = 70 + (int)Math.Min(10, sent * 10 / total);
                            Emit("sdb_push", pct, $"Uploaded {sent:N0}/{total:N0} bytes...");
                        }
                    },
                    cancellationToken: ct).ConfigureAwait(false);

                Emit("sdb_install", 82, $"Installing {pkgInfo.PackageId} v{pkgInfo.Version} on TV...");
                if (options.Automatic is { } consent && !consent.StillEnabled())
                    throw new InvalidDataException("TV is no longer enrolled.");
                installResult = await sdb.InstallPackageAsync(
                    pkgInfo.PackageId,
                    remotePath,
                    pkgInfo.PackageExtension,
                    onOutput: line =>
                    {
                        if (!string.IsNullOrWhiteSpace(line))
                        {
                            Emit("sdb_install", 85, line.Trim());
                        }
                    },
                    cancellationToken: ct).ConfigureAwait(false);

                if (!installResult.Success &&
                    string.Equals(installResult.ErrorCategory, SdbErrorCatalog.CategoryAuthorCertificateMismatch, StringComparison.Ordinal) &&
                    options.ReinstallOnAuthorMismatch)
                {
                    Emit("sdb_install", 87, $"Author certificate mismatch ([118, -22]); uninstalling previous {pkgInfo.PackageId} and retrying...");
                    SdbInstallResult uninstallResult = await sdb.UninstallPackageAsync(
                        pkgInfo.PackageId,
                        cancellationToken: ct).ConfigureAwait(false);

                    if (!uninstallResult.Success)
                    {
                        string msg = $"Failed to uninstall conflicting package '{pkgInfo.PackageId}': {uninstallResult.UserGuidance}";
                        Emit("failed", 87, msg);
                        return new InstallResult
                        {
                            Success = false,
                            Blocker = BlockerAuthorCertMismatch,
                            Error = msg,
                            Guidance = uninstallResult.UserGuidance,
                            TvIp = tvIp,
                            Duid = duid,
                            TvPlatformVersion = tvPlatformVersion,
                            PackageId = pkgInfo.PackageId,
                            AppId = pkgInfo.AppId,
                            PackageVersion = pkgInfo.Version,
                            PackageApiVersion = pkgInfo.ApiVersion,
                            ReleaseTag = releaseTag,
                            UnsignedSha256 = unsignedSha256,
                            CertExpiringSoon = certExpiringSoon,
                            SdbInstall = uninstallResult
                        };
                    }

                    reinstalledOnMismatch = true;
                    installResult = await sdb.InstallPackageAsync(
                        pkgInfo.PackageId,
                        remotePath,
                        pkgInfo.PackageExtension,
                        onOutput: line =>
                        {
                            if (!string.IsNullOrWhiteSpace(line))
                            {
                                Emit("sdb_install", 89, line.Trim());
                            }
                        },
                        cancellationToken: ct).ConfigureAwait(false);
                }
            }
            finally
            {
                if (pushStarted && sdb.IsConnected)
                {
                    try
                    {
                        using var cleanupCts = new CancellationTokenSource(TimeSpan.FromSeconds(5));
                        await sdb.CleanTempAsync(remotePath, cleanupCts.Token).ConfigureAwait(false);
                    }
                    catch
                    {
                        // Best-effort remote temp cleanup with bounded timeout independent of outer ct.
                    }
                }
            }

            if (!installResult.Success)
            {
                string blocker = string.Equals(installResult.ErrorCategory, SdbErrorCatalog.CategoryAuthorCertificateMismatch, StringComparison.Ordinal)
                    ? BlockerAuthorCertMismatch
                    : BlockerInstallFailed;
                Emit("failed", 90, $"TV install failed ({installResult.ErrorCode ?? "unknown"}): {installResult.UserGuidance}");
                return new InstallResult
                {
                    Success = false,
                    Blocker = blocker,
                    Error = $"TV package install failed ({installResult.ErrorCode ?? "unknown"}).",
                    Guidance = installResult.UserGuidance,
                    TvIp = tvIp,
                    Duid = duid,
                    TvPlatformVersion = tvPlatformVersion,
                    PackageId = pkgInfo.PackageId,
                    AppId = pkgInfo.AppId,
                    PackageVersion = pkgInfo.Version,
                    PackageApiVersion = pkgInfo.ApiVersion,
                    ReleaseTag = releaseTag,
                    UnsignedSha256 = unsignedSha256,
                    ReinstalledAfterAuthorMismatch = reinstalledOnMismatch,
                    CertExpiringSoon = certExpiringSoon,
                    SdbInstall = installResult
                };
            }

            Emit("sdb_install", 91, $"Installed {pkgInfo.PackageId} v{pkgInfo.Version} successfully.");

            // 8. Launch app unless --no-launch was set. Preserve package-install success if TV rejects or times out launch.
            int? launchedPid = null;
            string launchOutcome = InstallDiagnostics.LaunchSkipped;
            bool launchFailed = false;
            bool launchTimedOut = false;
            if (!options.NoLaunch)
            {
                Emit("sdb_launch", 94, $"Launching {pkgInfo.AppId} on TV...");
                try
                {
                    launchedPid = await sdb.LaunchAppAsync(pkgInfo.AppId, ct).ConfigureAwait(false);
                    launchOutcome = launchedPid.HasValue
                        ? InstallDiagnostics.LaunchPidState
                        : InstallDiagnostics.LaunchAcceptedNoPid;
                    Emit("sdb_launch", 96, launchedPid.HasValue
                        ? $"Launched {pkgInfo.AppId} (PID {launchedPid.Value})."
                        : $"Launched {pkgInfo.AppId}.");
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested)
                {
                    throw;
                }
                catch (Exception ex) when (ex is OperationCanceledException or TimeoutException)
                {
                    launchOutcome = InstallDiagnostics.LaunchTimeout;
                    launchFailed = true;
                    launchTimedOut = true;
                    Emit("sdb_launch", 96, $"Installed {pkgInfo.PackageId} v{pkgInfo.Version}, but launching on TV timed out. Open Herald from Apps on your TV.");
                }
                catch (Exception ex) when (ex is SdbException or IOException or InvalidDataException)
                {
                    launchOutcome = InstallDiagnostics.LaunchRejected;
                    launchFailed = true;
                    Emit("sdb_launch", 96, $"Installed {pkgInfo.PackageId} v{pkgInfo.Version}, but TV rejected automatic launch. Open Herald from Apps on your TV.");
                }
            }

            // 9. Probe Herald's verified HTTPS :7979/v1/info endpoint (bounded HTTPS-only retry loop).
            HeraldReceiverInfo? heraldInfo = null;
            string probeOutcome = HeraldProbeOutcome.Skipped;
            string? firstProbeOutcome = null;
            int? probeHttpStatus = null;
            int probeAttempts = 0;
            int probeElapsedMs = 0;
            if (!launchFailed)
            {
                Emit("herald_probe", 97, $"Checking Herald receiver at https://{tvIp}:{options.HeraldPort}/v1/info...");
                HeraldPollSummary poll = await PollHeraldReceiverDetailedAsync(
                    tvIp,
                    options.HeraldPort,
                    options.HeraldProbeTimeout,
                    options.HeraldProbePollInterval,
                    ct).ConfigureAwait(false);
                heraldInfo = poll.Info;
                probeOutcome = poll.LastOutcome;
                firstProbeOutcome = poll.FirstOutcome;
                probeHttpStatus = poll.HttpStatus;
                probeAttempts = poll.Attempts;
                probeElapsedMs = poll.ElapsedMs;
            }

            // 9b. When a foreground user install launched Herald and :7979 did not answer,
            // gather one bounded post-probe liveness signal (passive appid2pid first, else one
            // bounded diagnostic execute check + short HTTPS recheck) without altering install outcome.
            int? recheckPid = null;
            string liveness = InstallDiagnostics.LivenessSkipped;
            string livenessMethod = InstallDiagnostics.LivenessMethodNone;
            if (heraldInfo is null &&
                !options.NoLaunch &&
                !launchFailed &&
                options.Automatic is null &&
                options.HeraldProbeTimeout > TimeSpan.Zero &&
                probeAttempts > 0 &&
                !string.Equals(probeOutcome, HeraldProbeOutcome.Skipped, StringComparison.Ordinal) &&
                sdb.IsConnected)
            {
                liveness = InstallDiagnostics.LivenessUnknown;
                try
                {
                    bool supportsAppId2Pid = caps.Raw.TryGetValue("appid2pid_support", out string? capVal) &&
                                             string.Equals(capVal, "enabled", StringComparison.OrdinalIgnoreCase);
                    if (supportsAppId2Pid)
                    {
                        recheckPid = await sdb.TryGetRunningPidAsync(pkgInfo.AppId, ct).ConfigureAwait(false);
                        if (recheckPid.HasValue)
                        {
                            livenessMethod = InstallDiagnostics.LivenessMethodAppId2Pid;
                        }
                    }

                    if (!recheckPid.HasValue)
                    {
                        Emit("herald_probe", 98, "Receiver did not answer on :7979; checking launch status over SDB...");
                        livenessMethod = InstallDiagnostics.LivenessMethodExecute;
                        TimeSpan activeRecheckLimit = options.SdbControlTimeout > TimeSpan.Zero && options.SdbControlTimeout < TimeSpan.FromSeconds(3)
                            ? options.SdbControlTimeout
                            : TimeSpan.FromSeconds(3);
                        using var activeRecheckCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                        activeRecheckCts.CancelAfter(activeRecheckLimit);
                        recheckPid = await sdb.LaunchAppAsync(pkgInfo.AppId, activeRecheckCts.Token).ConfigureAwait(false);

                        // Give a freshly restarted process one brief final HTTPS recheck.
                        HeraldProbeResult recheckProbe = await TvDiscovery.ProbeHeraldDetailedAsync(
                            tvIp,
                            options.HeraldPort,
                            TimeSpan.FromMilliseconds(1500),
                            ct).ConfigureAwait(false);
                        probeAttempts++;
                        probeElapsedMs += recheckProbe.ElapsedMs;
                        firstProbeOutcome ??= probeOutcome;
                        probeOutcome = recheckProbe.Outcome;
                        probeHttpStatus = recheckProbe.HttpStatus;
                        if (recheckProbe.Info is not null)
                        {
                            heraldInfo = recheckProbe.Info;
                        }
                    }

                    if (recheckPid.HasValue)
                    {
                        if (launchedPid.HasValue)
                        {
                            liveness = recheckPid.Value == launchedPid.Value
                                ? InstallDiagnostics.LivenessSamePid
                                : InstallDiagnostics.LivenessPidChanged;
                        }
                        else
                        {
                            liveness = InstallDiagnostics.LivenessRunningPid;
                        }
                    }
                }
                catch (OperationCanceledException) when (ct.IsCancellationRequested)
                {
                    throw;
                }
                catch (Exception)
                {
                    // Diagnostic liveness probing must never fail an already-completed package install.
                }
            }

            InstallDiagnostics diagnostics = InstallDiagnostics.Create(
                installerVersion: CliCommandRouter.AppVersion,
                platform: tvPlatformVersion,
                model: caps.ModelName,
                arch: caps.CpuArch,
                packageVersion: pkgInfo.Version,
                packageApiVersion: pkgInfo.ApiVersion,
                releaseTag: releaseTag,
                unsignedSha256: unsignedSha256,
                launch: launchOutcome,
                launchPid: launchedPid,
                recheckPid: recheckPid,
                probe: probeOutcome,
                firstProbe: firstProbeOutcome,
                httpStatus: probeHttpStatus,
                attempts: probeAttempts,
                elapsedMs: probeElapsedMs,
                liveness: liveness,
                livenessMethod: livenessMethod,
                runningVersion: heraldInfo?.Version,
                excludeDuid: duid);

            if (launchFailed)
            {
                string launchErr = launchTimedOut
                    ? $"Herald {pkgInfo.Version} was installed on the TV, but automatic launch timed out."
                    : $"Herald {pkgInfo.Version} was installed on the TV, but the TV rejected automatic launch.";
                string launchGuidance = launchTimedOut
                    ? $"Herald {pkgInfo.Version} is installed on the TV, but automatic launch timed out. Open Herald from Apps on your TV to complete pairing."
                    : $"Herald {pkgInfo.Version} is installed on the TV, but automatic launch was rejected. Open Herald from Apps on your TV to complete pairing.";
                Emit("failed", 96, launchGuidance);
                return new InstallResult
                {
                    Success = false,
                    PackageInstalled = true,
                    Blocker = BlockerLaunchRejected,
                    Error = launchErr,
                    Guidance = launchGuidance,
                    TvIp = tvIp,
                    Duid = duid,
                    TvPlatformVersion = tvPlatformVersion,
                    PackageId = pkgInfo.PackageId,
                    AppId = pkgInfo.AppId,
                    PackageVersion = pkgInfo.Version,
                    PackageApiVersion = pkgInfo.ApiVersion,
                    ReleaseTag = releaseTag,
                    UnsignedSha256 = unsignedSha256,
                    LaunchedPid = null,
                    ReinstalledAfterAuthorMismatch = reinstalledOnMismatch,
                    CertExpiringSoon = certExpiringSoon,
                    HeraldInfo = null,
                    SdbInstall = installResult,
                    BootstrapSecret = bootstrapSecret,
                    BootstrapExpiresInSeconds = bootstrapTtlSeconds,
                    BootstrapClient = normalizedBootstrapClient,
                    Diagnostics = diagnostics
                };
            }

            string doneMessage = heraldInfo is not null
                ? $"Herald v{heraldInfo.Version ?? pkgInfo.Version} is live! TLS fingerprint: {heraldInfo.GroupedFingerprint}"
                : $"Herald {pkgInfo.Version} installed. Open Herald on your TV to complete pairing.";
            Emit("done", 100, doneMessage);

            return new InstallResult
            {
                Success = true,
                PackageInstalled = true,
                Guidance = doneMessage,
                TvIp = tvIp,
                Duid = duid,
                TvPlatformVersion = tvPlatformVersion,
                PackageId = pkgInfo.PackageId,
                AppId = pkgInfo.AppId,
                PackageVersion = pkgInfo.Version,
                PackageApiVersion = pkgInfo.ApiVersion,
                ReleaseTag = releaseTag,
                UnsignedSha256 = unsignedSha256,
                LaunchedPid = launchedPid,
                ReinstalledAfterAuthorMismatch = reinstalledOnMismatch,
                CertExpiringSoon = certExpiringSoon,
                HeraldInfo = heraldInfo,
                SdbInstall = installResult,
                BootstrapSecret = bootstrapSecret,
                BootstrapExpiresInSeconds = bootstrapTtlSeconds,
                BootstrapClient = normalizedBootstrapClient,
                Diagnostics = diagnostics
            };
        }
        catch (OperationCanceledException)
        {
            Emit("failed", 0, "Install cancelled.");
            throw;
        }
        catch (TvShowingException ex)
        {
            // Thrown before anything is uploaded. The schedule tries again.
            Emit("failed", 0, ex.Message);
            throw;
        }
        catch (Exception ex)
        {
            Emit("failed", 0, ex.Message);
            return new InstallResult
            {
                Success = false,
                Blocker = BlockerInstallFailed,
                Error = ex.Message,
                Guidance = "Inspect the error message above and retry.",
                TvIp = tvIp,
                Duid = duid,
                TvPlatformVersion = tvPlatformVersion,
                PackageId = pkgInfo?.PackageId,
                AppId = pkgInfo?.AppId,
                PackageVersion = pkgInfo?.Version,
                PackageApiVersion = pkgInfo?.ApiVersion,
                ReleaseTag = releaseTag,
                UnsignedSha256 = unsignedSha256,
                CertExpiringSoon = certExpiringSoon
            };
        }
        finally
        {
            TryDeleteDirectory(tempDir);
        }
    }

    private static (string Secret, byte[] ManifestUtf8) CreateSignedBootstrapManifest(
        int ttlSeconds,
        string? boundClient,
        DateTimeOffset nowUtc)
    {
        byte[] rawSecret = RandomNumberGenerator.GetBytes(32);
        string secret = "hb_" + Convert.ToBase64String(rawSecret).TrimEnd('=').Replace('+', '-').Replace('/', '_');
        byte[] hashBytes = SHA256.HashData(Encoding.UTF8.GetBytes("bootstrap\0" + secret));
        string hashHex = Convert.ToHexString(hashBytes).ToLowerInvariant();
        string nonceHex = Convert.ToHexString(RandomNumberGenerator.GetBytes(16)).ToLowerInvariant();
        long issuedAt = nowUtc.ToUnixTimeSeconds();
        long expiresAt = issuedAt + ttlSeconds;

        var payload = new Dictionary<string, object>(StringComparer.Ordinal)
        {
            ["v"] = 1,
            ["hash"] = hashHex,
            ["nonce"] = nonceHex,
            ["issued_at"] = issuedAt,
            ["expires_at"] = expiresAt
        };
        if (boundClient is not null)
        {
            payload["client"] = boundClient;
        }

        byte[] utf8 = JsonSerializer.SerializeToUtf8Bytes(payload);
        if (utf8.Length > 1024)
        {
            throw new InvalidOperationException("Bootstrap manifest exceeds 1024-byte limit.");
        }
        return (secret, utf8);
    }

    private sealed record HeraldPollSummary(
        HeraldReceiverInfo? Info,
        string LastOutcome,
        string? FirstOutcome,
        int? HttpStatus,
        int Attempts,
        int ElapsedMs);

    private static async Task<HeraldPollSummary> PollHeraldReceiverDetailedAsync(
        string tvIp,
        int heraldPort,
        TimeSpan timeout,
        TimeSpan pollInterval,
        CancellationToken ct)
    {
        if (timeout <= TimeSpan.Zero || heraldPort is < 1 or > 65535)
        {
            return new HeraldPollSummary(null, HeraldProbeOutcome.Skipped, null, null, 0, 0);
        }

        var sw = Stopwatch.StartNew();
        TimeSpan effectivePoll = pollInterval <= TimeSpan.Zero ? TimeSpan.FromMilliseconds(250) : pollInterval;
        TimeSpan maxPerRequest = TimeSpan.FromMilliseconds(2500);
        TimeSpan minUsefulAttempt = TimeSpan.FromMilliseconds(250);
        int attempts = 0;
        string? firstOutcome = null;
        string lastOutcome = HeraldProbeOutcome.Timeout;
        int? lastHttpStatus = null;
        bool hasMeaningfulOutcome = false;

        while (true)
        {
            ct.ThrowIfCancellationRequested();
            TimeSpan remaining = timeout - sw.Elapsed;
            if (remaining <= TimeSpan.Zero || (attempts > 0 && remaining < minUsefulAttempt))
            {
                return new HeraldPollSummary(null, lastOutcome, firstOutcome, lastHttpStatus, attempts, (int)sw.ElapsedMilliseconds);
            }

            TimeSpan reqTimeout = remaining < maxPerRequest ? remaining : maxPerRequest;
            attempts++;
            HeraldProbeResult probe = await TvDiscovery.ProbeHeraldDetailedAsync(
                tvIp,
                heraldPort,
                reqTimeout,
                ct).ConfigureAwait(false);

            firstOutcome ??= probe.Outcome;
            bool truncatedTimeout = probe.Outcome == HeraldProbeOutcome.Timeout && reqTimeout < maxPerRequest;
            if (!truncatedTimeout || !hasMeaningfulOutcome)
            {
                lastOutcome = probe.Outcome;
                lastHttpStatus = probe.HttpStatus;
                if (probe.Outcome is not HeraldProbeOutcome.Timeout and not HeraldProbeOutcome.Unknown)
                {
                    hasMeaningfulOutcome = true;
                }
            }

            if (probe.Info is not null)
            {
                return new HeraldPollSummary(probe.Info, HeraldProbeOutcome.Ok, firstOutcome, probe.HttpStatus, attempts, (int)sw.ElapsedMilliseconds);
            }

            remaining = timeout - sw.Elapsed;
            if (remaining < minUsefulAttempt)
            {
                return new HeraldPollSummary(null, lastOutcome, firstOutcome, lastHttpStatus, attempts, (int)sw.ElapsedMilliseconds);
            }

            TimeSpan maxDelay = remaining - minUsefulAttempt;
            if (maxDelay <= TimeSpan.Zero)
            {
                return new HeraldPollSummary(null, lastOutcome, firstOutcome, lastHttpStatus, attempts, (int)sw.ElapsedMilliseconds);
            }

            TimeSpan delay = maxDelay < effectivePoll ? maxDelay : effectivePoll;
            await Task.Delay(delay, ct).ConfigureAwait(false);
        }
    }

    /// <summary>
    /// Tizen 4.0 and older TVs enforce <c>libcert-svc-validator-plugin.so</c> checks requiring
    /// a Samsung-signed <c>device-profile.xml</c> in the TV's <c>sdk_tools</c> directory
    /// (equivalent to Tizen Studio's "Permit to install applications").
    /// </summary>
    public static bool RequiresDeviceProfileXml(string? tvPlatformVersion)
    {
        if (!HeraldReleaseClient.TryNormalizePlatformVersion(tvPlatformVersion, out string normalized))
        {
            return false;
        }

        int dot = normalized.IndexOf('.');
        string majorStr = dot >= 0 ? normalized[..dot] : normalized;
        return int.TryParse(majorStr, System.Globalization.NumberStyles.None, System.Globalization.CultureInfo.InvariantCulture, out int major)
            && major > 0
            && major < 5;
    }

    internal static string ResolveRemoteTempDir(string? sdkToolPath)
    {
        if (!string.IsNullOrWhiteSpace(sdkToolPath))
        {
            string trimmed = sdkToolPath.Trim().TrimEnd('/');
            if (trimmed.StartsWith('/') &&
                !trimmed.Contains("..", StringComparison.Ordinal) &&
                SafeRemoteDirRegex().IsMatch(trimmed))
            {
                return trimmed;
            }
        }

        return DefaultRemoteToolDir;
    }

    internal static string CreatePrivateTempDirectory()
    {
        string path = Path.Combine(Path.GetTempPath(), $"herald-tizen-install-{Guid.NewGuid():N}");
        Directory.CreateDirectory(path);
        if (!OperatingSystem.IsWindows())
        {
            File.SetUnixFileMode(
                path,
                UnixFileMode.UserRead | UnixFileMode.UserWrite | UnixFileMode.UserExecute);
        }

        return path;
    }

    internal static void TryDeleteDirectory(string path)
    {
        try
        {
            if (Directory.Exists(path))
            {
                Directory.Delete(path, recursive: true);
            }
        }
        catch
        {
            // Best-effort temp cleanup.
        }
    }

    private static async Task<string> CopyAndHashFileAsync(
        string sourcePath,
        string destinationPath,
        long maxBytes,
        CancellationToken ct)
    {
        using var sha = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        await using var input = new FileStream(sourcePath, FileMode.Open, FileAccess.Read, FileShare.Read, 64 * 1024, useAsync: true);
        await using var output = new FileStream(destinationPath, FileMode.CreateNew, FileAccess.Write, FileShare.None, 64 * 1024, useAsync: true);

        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        int read;
        while ((read = await input.ReadAsync(buffer, ct).ConfigureAwait(false)) > 0)
        {
            total += read;
            if (total > maxBytes)
            {
                throw new InvalidDataException($"Local package exceeds maximum allowed size ({maxBytes} bytes).");
            }

            sha.AppendData(buffer, 0, read);
            await output.WriteAsync(buffer.AsMemory(0, read), ct).ConfigureAwait(false);
        }

        if (total == 0)
        {
            throw new InvalidDataException("Local package file is empty.");
        }

        await output.FlushAsync(ct).ConfigureAwait(false);
        return Convert.ToHexString(sha.GetHashAndReset()).ToLowerInvariant();
    }

    internal static string NormalizeSha256Hex(string raw)
    {
        if (string.IsNullOrWhiteSpace(raw))
        {
            throw new ArgumentException("Expected SHA-256 digest must not be empty (expected 64 hexadecimal characters).", nameof(raw));
        }

        string trimmed = raw.Trim();
        if (trimmed.StartsWith("sha256:", StringComparison.OrdinalIgnoreCase))
        {
            trimmed = trimmed["sha256:".Length..].Trim();
        }

        if (trimmed.Length != 64 || !Sha256HexRegex().IsMatch(trimmed))
        {
            throw new ArgumentException($"Expected SHA-256 '{raw}' is not a valid 64-character hex digest.", nameof(raw));
        }

        return trimmed.ToLowerInvariant();
    }

    [GeneratedRegex(@"^[0-9a-fA-F]{64}$", RegexOptions.CultureInvariant)]
    private static partial Regex Sha256HexRegex();

    [GeneratedRegex(@"^/[A-Za-z0-9._/@+-]{1,256}$", RegexOptions.CultureInvariant)]
    private static partial Regex SafeRemoteDirRegex();
}
