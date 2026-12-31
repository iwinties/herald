using System.Globalization;
using System.Text.RegularExpressions;
using Herald.TizenInstaller.Sdb;
using Herald.TizenInstaller.Signing;

namespace Herald.TizenInstaller.App;

/// <summary>
/// Sanitized, privacy-safe installation and launch diagnostics.
/// Built from an explicit allowlist of non-identifying platform, package, PID, and HTTPS probe fields;
/// never includes IP addresses, user-assigned device names, DUIDs, MAC addresses, serial numbers,
/// certificate fingerprints, pairing secrets, OAuth data, raw exceptions, or raw SDB output.
/// </summary>
public sealed record InstallDiagnostics
{
    public const string LaunchPidState = "pid";
    public const string LaunchAcceptedNoPid = "accepted_no_pid";
    public const string LaunchRejected = "rejected";
    public const string LaunchTimeout = "timeout";
    public const string LaunchSkipped = "skipped";
    public const string LaunchUnknown = "unknown";

    public const string LivenessSamePid = "same_pid";
    public const string LivenessPidChanged = "pid_changed";
    public const string LivenessRunningPid = "running_pid";
    public const string LivenessUnknown = "unknown";
    public const string LivenessSkipped = "skipped";

    public const string LivenessMethodAppId2Pid = "appid2pid";
    public const string LivenessMethodExecute = "execute";
    public const string LivenessMethodNone = "none";

    public required string InstallerVersion { get; init; }
    public string? Platform { get; init; }
    public string? Model { get; init; }
    public string? Arch { get; init; }
    public string? PackageVersion { get; init; }
    public string? PackageApiVersion { get; init; }
    public string? ReleaseTag { get; init; }
    public string? Artifact { get; init; }
    public required string Launch { get; init; }
    public int? LaunchPid { get; init; }
    public int? RecheckPid { get; init; }
    public required string Probe { get; init; }
    public string? FirstProbe { get; init; }
    public int? HttpStatus { get; init; }
    public int Attempts { get; init; }
    public int ElapsedMs { get; init; }
    public required string Liveness { get; init; }
    public required string LivenessMethod { get; init; }
    public string? RunningVersion { get; init; }
    public required string Summary { get; init; }

    private static readonly Regex PlatformGrammarRegex = new(
        @"^\d{1,2}\.\d{1,2}(?:\.\d{1,2})?$",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    private static readonly Regex SemVerGrammarRegex = new(
        @"^\d{1,3}\.\d{1,3}\.\d{1,3}(?:-(?:alpha|beta|rc|dev|pre)(?:\.\d{1,3})?)?$",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    private static readonly Regex ReleaseTagGrammarRegex = new(
        @"^v\d{1,3}\.\d{1,3}\.\d{1,3}(?:-(?:alpha|beta|rc|dev|pre)(?:\.\d{1,3})?)?$",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    private static readonly Regex FullSha256HexRegex = new(
        @"^[0-9a-fA-F]{64}$",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    private static readonly Regex SamsungModelCodeRegex = new(
        @"^(?:UN|UE|UA|QN|QE|QA|GQ|GU|LH|HG|BE|LS|QB|QM|QH)[0-9]{2}[A-Z0-9]{2,12}$",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    public static InstallDiagnostics Create(
        string? installerVersion,
        string? platform,
        string? model,
        string? arch,
        string? packageVersion,
        string? packageApiVersion,
        string? releaseTag,
        string? unsignedSha256,
        string launch,
        int? launchPid,
        int? recheckPid,
        string probe,
        string? firstProbe,
        int? httpStatus,
        int attempts,
        int elapsedMs,
        string liveness,
        string livenessMethod,
        string? runningVersion,
        string? excludeDuid = null)
    {
        string? duid = string.IsNullOrWhiteSpace(excludeDuid) ? null : excludeDuid.Trim();
        string cleanInstaller = StripDuid(SanitizeVersion(installerVersion), duid) ?? "unknown";
        string? cleanPlatform = StripDuid(NormalizePlatform(platform), duid);
        string? cleanModel = StripDuid(SanitizeModel(model), duid);
        string? cleanArch = StripDuid(SanitizeArch(arch), duid);
        string? cleanPkgVer = StripDuid(SanitizeVersion(packageVersion), duid);
        string? cleanApiVer = StripDuid(NormalizePlatform(packageApiVersion), duid);
        string? cleanTag = StripDuid(SanitizeTag(releaseTag), duid);
        string? cleanArtifact = StripDuid(SanitizeArtifactPrefix(unsignedSha256), duid);
        string cleanLaunch = NormalizeAllowed(
            launch,
            LaunchUnknown,
            LaunchPidState, LaunchAcceptedNoPid, LaunchRejected, LaunchTimeout, LaunchSkipped, LaunchUnknown);
        string cleanProbe = NormalizeProbeOutcome(probe);
        string? cleanFirstProbe = !string.IsNullOrWhiteSpace(firstProbe)
            ? NormalizeProbeOutcome(firstProbe)
            : null;
        if (string.Equals(cleanFirstProbe, cleanProbe, StringComparison.Ordinal))
        {
            cleanFirstProbe = null;
        }
        int? cleanHttpStatus = httpStatus is >= 100 and <= 599 ? httpStatus : null;
        int cleanAttempts = Math.Clamp(attempts, 0, 1000);
        int cleanElapsedMs = Math.Clamp(elapsedMs, 0, 600_000);
        int? cleanLaunchPid = FilterDuidPid(launchPid, duid);
        int? cleanRecheckPid = FilterDuidPid(recheckPid, duid);
        string cleanLiveness = NormalizeAllowed(
            liveness,
            LivenessUnknown,
            LivenessSamePid, LivenessPidChanged, LivenessRunningPid, LivenessUnknown, LivenessSkipped);
        string cleanLivenessMethod = NormalizeAllowed(
            livenessMethod,
            LivenessMethodNone,
            LivenessMethodAppId2Pid, LivenessMethodExecute, LivenessMethodNone);
        string? cleanRunning = StripDuid(SanitizeVersion(runningVersion), duid);

        string summary = BuildSummary(
            cleanPlatform,
            cleanModel,
            cleanArch,
            cleanPkgVer,
            cleanApiVer,
            cleanTag,
            cleanArtifact,
            cleanLaunch,
            cleanLaunchPid,
            cleanRecheckPid,
            cleanProbe,
            cleanFirstProbe,
            cleanHttpStatus,
            cleanElapsedMs,
            cleanLiveness,
            cleanRunning);
        if (ContainsExcludedDuid(summary, duid))
        {
            summary = BuildSummary(
                null, null, null, null, null, null, null,
                cleanLaunch, null, null, cleanProbe, null,
                cleanHttpStatus, cleanElapsedMs, LivenessSkipped, null);
        }

        return new InstallDiagnostics
        {
            InstallerVersion = cleanInstaller,
            Platform = cleanPlatform,
            Model = cleanModel,
            Arch = cleanArch,
            PackageVersion = cleanPkgVer,
            PackageApiVersion = cleanApiVer,
            ReleaseTag = cleanTag,
            Artifact = cleanArtifact,
            Launch = cleanLaunch,
            LaunchPid = cleanLaunchPid,
            RecheckPid = cleanRecheckPid,
            Probe = cleanProbe,
            FirstProbe = cleanFirstProbe,
            HttpStatus = cleanHttpStatus,
            Attempts = cleanAttempts,
            ElapsedMs = cleanElapsedMs,
            Liveness = cleanLiveness,
            LivenessMethod = cleanLivenessMethod,
            RunningVersion = cleanRunning,
            Summary = summary
        };
    }

    internal static string BuildSummary(
        string? platform,
        string? model,
        string? arch,
        string? packageVersion,
        string? packageApiVersion,
        string? releaseTag,
        string? artifact,
        string launch,
        int? launchPid,
        int? recheckPid,
        string probe,
        string? firstProbe,
        int? httpStatus,
        int elapsedMs,
        string liveness,
        string? runningVersion)
    {
        var sections = new List<string>(5);

        // Section 1: TV platform/model/arch
        var tvParts = new List<string>(4) { "H1" };
        if (platform is not null) tvParts.Add("T" + platform);
        if (model is not null) tvParts.Add(model);
        if (arch is not null) tvParts.Add(arch);
        sections.Add(string.Join(' ', tvParts));

        // Section 2: Package metadata
        var pkgParts = new List<string>(4);
        if (packageVersion is not null) pkgParts.Add("R" + packageVersion);
        if (packageApiVersion is not null) pkgParts.Add("API" + packageApiVersion);
        if (releaseTag is not null) pkgParts.Add(releaseTag);
        else if (artifact is not null) pkgParts.Add(artifact);
        if (pkgParts.Count > 0) sections.Add(string.Join(' ', pkgParts));

        // Section 3: Launch PID state
        if (launchPid.HasValue && recheckPid.HasValue)
        {
            sections.Add(launchPid.Value == recheckPid.Value
                ? $"PID {launchPid.Value}"
                : $"PID {launchPid.Value}>{recheckPid.Value}");
        }
        else if (launchPid.HasValue)
        {
            sections.Add($"PID {launchPid.Value}");
        }
        else if (recheckPid.HasValue)
        {
            sections.Add($"PID ?->{recheckPid.Value}");
        }
        else
        {
            sections.Add($"L:{launch}");
        }

        // Section 4: HTTPS :7979 probe outcome
        string shortProbe = ShortenProbeOutcome(probe);
        if (httpStatus.HasValue && probe == HeraldProbeOutcome.HttpError)
        {
            shortProbe = $"http{httpStatus.Value}";
        }
        if (firstProbe is not null && firstProbe != probe)
        {
            shortProbe = ShortenProbeOutcome(firstProbe) + ">" + shortProbe;
        }
        int elapsedSec = elapsedMs > 0 ? Math.Max(1, (int)Math.Round(elapsedMs / 1000.0)) : 0;
        string probeSection = elapsedSec > 0 ? $"7979 {shortProbe} {elapsedSec}s" : $"7979 {shortProbe}";
        if (runningVersion is not null)
        {
            probeSection += $" v{runningVersion}";
        }
        sections.Add(probeSection);

        // Section 5: Liveness outcome when relevant
        if (liveness is not LivenessSkipped and not LivenessUnknown)
        {
            sections.Add(liveness);
        }

        return string.Join(" | ", sections);
    }

    private static string ShortenProbeOutcome(string outcome) => outcome switch
    {
        HeraldProbeOutcome.ConnectionRefused => "refused",
        HeraldProbeOutcome.TlsError => "tls",
        HeraldProbeOutcome.HttpError => "http",
        HeraldProbeOutcome.InvalidJson => "badjson",
        HeraldProbeOutcome.WrongApp => "wrongapp",
        HeraldProbeOutcome.CertMismatch => "cert",
        _ => outcome
    };

    private static string NormalizeProbeOutcome(string? value) => NormalizeAllowed(
        value,
        HeraldProbeOutcome.Unknown,
        HeraldProbeOutcome.Ok,
        HeraldProbeOutcome.ConnectionRefused,
        HeraldProbeOutcome.Timeout,
        HeraldProbeOutcome.Unreachable,
        HeraldProbeOutcome.Reset,
        HeraldProbeOutcome.TlsError,
        HeraldProbeOutcome.HttpError,
        HeraldProbeOutcome.InvalidJson,
        HeraldProbeOutcome.WrongApp,
        HeraldProbeOutcome.CertMismatch,
        HeraldProbeOutcome.Oversize,
        HeraldProbeOutcome.Skipped,
        HeraldProbeOutcome.Unknown);

    private static string NormalizeAllowed(string? value, string fallback, params string[] allowed)
    {
        if (string.IsNullOrWhiteSpace(value) || value.Length > 40) return fallback;
        string trimmed = value.Trim();
        foreach (string item in allowed)
        {
            if (string.Equals(trimmed, item, StringComparison.Ordinal))
            {
                return item;
            }
        }
        return fallback;
    }

    private static string? NormalizePlatform(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw) || raw.Length > 32) return null;
        return HeraldReleaseClient.TryNormalizePlatformVersion(raw, out string normalized) &&
               PlatformGrammarRegex.IsMatch(normalized)
            ? normalized
            : null;
    }

    private static bool ContainsExcludedDuid(string? value, string? duid)
    {
        if (string.IsNullOrEmpty(value) || string.IsNullOrEmpty(duid)) return false;
        return string.Equals(value, duid, StringComparison.OrdinalIgnoreCase) ||
               (duid.Length >= 6 && value.Contains(duid, StringComparison.OrdinalIgnoreCase));
    }

    private static string? StripDuid(string? value, string? duid) =>
        ContainsExcludedDuid(value, duid) ? null : value;

    private static int? FilterDuidPid(int? pid, string? duid)
    {
        if (pid is not > 0) return null;
        string text = pid.Value.ToString(CultureInfo.InvariantCulture);
        return ContainsExcludedDuid(text, duid) ? null : pid;
    }

    private static string? SanitizeModel(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw) || raw.Length > 32) return null;
        string trimmed = raw.Trim();
        return SamsungModelCodeRegex.IsMatch(trimmed) ? trimmed : null;
    }

    private static string? SanitizeArch(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw) || raw.Length > 32) return null;
        string lower = raw.Trim().ToLowerInvariant();
        return lower switch
        {
            "arm" or "armv7" or "armv7l" or "armhf" => "armv7",
            "arm64" or "aarch64" => "arm64",
            "x86" or "i386" or "i586" or "i686" => "x86",
            "x64" or "x86_64" or "amd64" => "x64",
            _ => null
        };
    }

    private static string? SanitizeVersion(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw) || raw.Length > 24) return null;
        string trimmed = raw.Trim();
        if (trimmed.StartsWith("v", StringComparison.OrdinalIgnoreCase) && trimmed.Length > 1 && char.IsDigit(trimmed[1]))
        {
            trimmed = trimmed[1..];
        }
        return SemVerGrammarRegex.IsMatch(trimmed) ? trimmed : null;
    }

    private static string? SanitizeTag(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw) || raw.Length > 24) return null;
        string trimmed = raw.Trim();
        return ReleaseTagGrammarRegex.IsMatch(trimmed) ? trimmed : null;
    }

    private static string? SanitizeArtifactPrefix(string? sha256)
    {
        if (string.IsNullOrWhiteSpace(sha256) || sha256.Length > 80) return null;
        string trimmed = sha256.Trim();
        return FullSha256HexRegex.IsMatch(trimmed) ? trimmed[..8].ToLowerInvariant() : null;
    }
}
