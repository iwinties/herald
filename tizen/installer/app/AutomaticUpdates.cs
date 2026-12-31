using System.Collections.Concurrent;
using System.Net;
using System.Text.Json;
using System.Text.RegularExpressions;
using Herald.TizenInstaller.Cert;
using Herald.TizenInstaller.Sdb;
using Herald.TizenInstaller.Signing;

namespace Herald.TizenInstaller.App;

// Enrollment is separate from signing profiles. A certificate can cover many TVs.
internal sealed record TvSubscription(string Tv, string Profile, string Duid, string Pin,
    Guid Consent, string Version, string Status, long? LastCheck, long NextCheck, long? WaitingSince = null);

internal sealed record UpdateGuard(TvSubscription Target, string InstalledVersion, string Candidate,
    HeraldTizenReleaseInfo Release, Func<bool> StillEnabled, bool WaitWhileBusy);

// Herald shows or plays something that an update would cut off.
internal sealed class TvShowingException() : Exception("Herald is showing or playing something on this TV.");

internal sealed class AutomaticUpdates(WebWizardOptions options, CertificateProfileStore profiles,
    InstallerWorkflow workflow, ConcurrentDictionary<string, string> jobs)
{
    private readonly object _gate = new();
    private readonly string _file = Path.Combine(profiles.DataDir, "automatic-updates.json");
    private readonly Func<SdbAuthKey> _sdbAuthKeyProvider = SdbAuthKeyStore.CreateLazyProvider(profiles.DataDir);
    private const int MaxTvs = 50;
    private DateTimeOffset _nextDiscovery;
    private const string Disabled = "disabled";
    // A page or card that never closes can't hold an update forever.
    private static readonly TimeSpan BusyRetry = TimeSpan.FromMinutes(10);
    private static readonly TimeSpan BusyLimit = TimeSpan.FromHours(24);
    private bool Official => options.DefaultReleaseOwner == HeraldReleaseClient.DefaultOwner &&
        options.DefaultReleaseRepo == HeraldReleaseClient.DefaultRepo;
    private static readonly Regex VersionPattern = new(@"\A(?:0|[1-9][0-9]{0,8})(?:\.(?:0|[1-9][0-9]{0,8})){2}\z");
    private static readonly Regex Asset = new(@"\AHeraldReceiver-([0-9]+\.[0-9]+\.[0-9]+)(-tizen40)?-unsigned\.tpk\z");

    private TvSubscription[] Read()
    {
        if (!File.Exists(_file)) return [];
        var file = new FileInfo(_file);
        if (file.LinkTarget != null || file.Length > 128 * 1024) throw new InvalidDataException("Invalid TV update settings.");
        var items = JsonSerializer.Deserialize<TvSubscription[]>(File.ReadAllBytes(_file));
        if (items is null || items.Length > MaxTvs || items.Any(x => x is null ||
            !IPAddress.TryParse(x.Tv, out _) || string.IsNullOrEmpty(x.Duid) ||
            (x.Status != Disabled && (x.Consent == Guid.Empty || !VersionPattern.IsMatch(x.Version ?? "") ||
                string.IsNullOrEmpty(x.Pin)))))
            throw new InvalidDataException("Invalid TV update settings.");
        return items;
    }

    private void Write(IEnumerable<TvSubscription> items)
    {
        string temp = _file + "." + Guid.NewGuid().ToString("N");
        try
        {
            var create = new FileStreamOptions { Mode = FileMode.CreateNew, Access = FileAccess.Write };
            if (!OperatingSystem.IsWindows()) create.UnixCreateMode = UnixFileMode.UserRead | UnixFileMode.UserWrite;
            using (var f = new FileStream(temp, create)) JsonSerializer.Serialize(f, items.ToArray());
            File.Move(temp, _file, overwrite: true);
        }
        finally { File.Delete(temp); }
    }

    internal object[] List()
    {
        lock (_gate) return Read().Where(r => r.Status != Disabled).Select(r => (object)new {
            r.Tv, host = r.Tv, r.Profile, r.Version, r.Status, r.LastCheck, r.NextCheck
        }).ToArray();
    }

    internal object[] DisabledTvs()
    {
        lock (_gate)
        {
            var entries = Read();
            return entries.Where(r => r.Status == Disabled &&
                    !entries.Any(active => active.Tv == r.Tv && active.Status != Disabled))
                .Select(r => r.Tv).Distinct().Select(tv => (object)new { tv, host = tv }).ToArray();
        }
    }

    // Keep the address and device ID so a restart or DHCP change cannot undo Turn off.
    private static TvSubscription OptOut(string tv, string duid) =>
        new(tv, "", duid, "", Guid.Empty, "", Disabled, null, 0);

    internal void Remove(string tv)
    {
        lock (_gate)
        {
            var entries = Read();
            if (entries.Any(r => r.Tv == tv && r.Status != Disabled))
                Write(entries.Select(r => r.Tv == tv ? OptOut(tv, r.Duid) : r));
        }
    }

    private bool Enabled(TvSubscription r)
    {
        lock (_gate) return Read().Any(x => x.Status != Disabled && x.Tv == r.Tv && x.Consent == r.Consent);
    }

    internal static bool Eligible(HeraldReceiverInfo? info, string? platform) =>
        info is { Edition: "tizen", Version: { } v } && !string.IsNullOrWhiteSpace(info.CertSha256) &&
        VersionPattern.IsMatch(v) &&
        HeraldReleaseClient.TryNormalizePlatformVersion(platform, out string normalizedPlatform) &&
        Version.TryParse(normalizedPlatform, out var os) && os.Major >= 4;

    private bool ValidProfile(string name, string duid) =>
        profiles.EvaluateStatus(name, duid) is CertificateProfileStatus.Valid or CertificateProfileStatus.ExpiringSoon;

    private string Enroll(string tv, string profile, string duid, HeraldReceiverInfo info, bool useDefault)
    {
        lock (_gate)
        {
            var entries = Read();
            var prior = entries.FirstOrDefault(r => r.Duid == duid) ?? entries.FirstOrDefault(r => r.Tv == tv);
            long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            // The router gave the same TV, with the same receiver certificate, another address. The new
            // consent stops a check that still runs against the old one.
            if (prior is { Status: not Disabled } && prior.Tv != tv && prior.Duid == duid && prior.Pin == info.CertSha256 &&
                !entries.Any(r => r.Status != Disabled && r.Tv == tv))
            {
                Write(entries.Select(r => ReferenceEquals(r, prior)
                    ? r with { Tv = tv, Profile = useDefault ? r.Profile : profile, Consent = Guid.NewGuid(), Status = "scheduled", NextCheck = now }
                    : r));
                return "enabled";
            }
            if (prior != null && useDefault)
                return prior.Status == Disabled ? "off" :
                    prior.Tv == tv && prior.Duid == duid && prior.Pin == info.CertSha256 ? "enabled" : "attention";
            // Only the explicit Enable action may supersede a saved opt-out.
            // A replacement TV at the same address must not erase the original TV's decision.
            var kept = entries.Where(r => r.Status != Disabled || r.Duid != duid).ToArray();
            if (kept.Length >= MaxTvs || kept.Any(r => r.Status != Disabled && (r.Tv == tv || r.Duid == duid)))
                throw new InvalidDataException("Already enrolled or the 50 TV limit was reached.");
            Write(kept.Append(new(tv, profile, duid, info.CertSha256, Guid.NewGuid(),
                info.Version!, "scheduled", null, now)));
            return "enabled";
        }
    }

    internal string AfterInstall(InstallOptions install, InstallResult result, bool autoUpdates)
    {
        bool installed = result.Success || result.PackageInstalled;
        if (!installed || string.IsNullOrWhiteSpace(result.Duid) ||
            result.PackageId != CliCommandRouter.DefaultPackageId || result.AppId != CliCommandRouter.DefaultAppId ||
            !IPAddress.TryParse(install.TvIp, out var ip)) return "unavailable";
        string tv = (ip.IsIPv4MappedToIPv6 ? ip.MapToIPv4() : ip).ToString();
        if (!autoUpdates || install.LocalTpkPath != null || !string.IsNullOrWhiteSpace(install.ReleaseTag) ||
            install.ExpectedSha256 != null || install.ReleaseOwner != HeraldReleaseClient.DefaultOwner ||
            install.ReleaseRepo != HeraldReleaseClient.DefaultRepo)
        {
            lock (_gate)
            {
                var entries = Read().Where(r => r.Duid != result.Duid).ToArray();
                if (entries.Length >= MaxTvs || entries.Any(r => r.Tv == tv && r.Status != Disabled)) return "attention";
                Write(entries.Append(OptOut(tv, result.Duid)));
            }
            return "off";
        }
        if (!result.Success || !Official || install.SdbPort != options.DefaultSdbPort || install.RestPort != options.DefaultRestPort ||
            install.HeraldPort != options.DefaultHeraldPort || !Eligible(result.HeraldInfo, result.TvPlatformVersion) ||
            result.HeraldInfo!.Version != result.PackageVersion || !ValidProfile(install.ProfileName, result.Duid))
            return "unavailable";
        return Enroll(tv, install.ProfileName, result.Duid, result.HeraldInfo, useDefault: true);
    }

    // Older installers stored signing profiles with TV identifiers, but no TV addresses.
    // Reuse the normal local discovery only while at least one identifier is unaccounted for.
    internal async Task DiscoverExistingAsync(DateTimeOffset now, CancellationToken ct,
        Func<CancellationToken, Task<IReadOnlyList<DiscoveredTv>>>? discover = null)
    {
        if (now < _nextDiscovery || !Official) return;
        _nextDiscovery = now.AddHours(1);
        TvSubscription[] known;
        lock (_gate) known = Read();
        var saved = profiles.List();
        // An enrolled TV that no longer answers may have another address now.
        var moved = known.Where(r => r.Status == "retry").ToDictionary(r => r.Duid, r => r.Profile);
        if (known.Length >= MaxTvs && moved.Count == 0) return;
        var remaining = saved.SelectMany(p => p.Duids).Where(id => moved.ContainsKey(id) || !known.Any(r => r.Duid == id)).ToHashSet();
        if (remaining.Count == 0) return;
        var found = discover != null ? await discover(ct).ConfigureAwait(false) :
            await TvDiscovery.ScanAsync(TimeSpan.FromSeconds(3), options.DefaultRestPort, options.DefaultHeraldPort,
                options.DefaultSdbPort, probeSdb: false, requiredApiVersion: null, ct: ct,
                sdbAuthKeyProvider: _sdbAuthKeyProvider).ConfigureAwait(false);
        foreach (var candidate in found)
        {
            ct.ThrowIfCancellationRequested();
            if (candidate.HeraldInfo is not { Edition: "tizen" } running ||
                known.Any(r => r.Status != Disabled && r.Tv == candidate.Ip)) continue;
            string key = WebWizardServer.CanonicalizeTvLockKey(candidate.Ip, options.DefaultSdbPort);
            if (!jobs.TryAdd(key, "enrollment")) continue;
            try
            {
                var device = await TvDiscovery.ProbeHostAsync(candidate.Ip, options.DefaultRestPort,
                    options.DefaultHeraldPort, options.DefaultSdbPort, probeSdb: true,
                    localLanAddresses: null, requiredApiVersion: null, ct: ct,
                    sdbAuthKeyProvider: _sdbAuthKeyProvider).ConfigureAwait(false);
                if (device.Duid is not { Length: > 0 } duid || !remaining.Contains(duid) ||
                    !Eligible(device.HeraldInfo, device.PlatformVersion) ||
                    device.HeraldInfo!.CertSha256 != running.CertSha256) continue;
                var matches = saved.Where(p => p.Duids.Contains(duid) && ValidProfile(p.Name, duid) &&
                    (!moved.TryGetValue(duid, out var used) || p.Name == used)).Take(2).ToArray();
                if (matches.Length == 1)
                    Enroll(device.Ip, matches[0].Name, duid, device.HeraldInfo, useDefault: true);
            }
            catch (Exception) when (!ct.IsCancellationRequested) { /* Recheck unavailable TVs next hour. */ }
            finally { jobs.TryRemove(key, out _); }
        }
    }

    private async Task<(DiscoveredTv Tv, HeraldReceiverInfo Herald)> InspectAsync(string tv, string profile, CancellationToken ct)
    {
        if (!Official)
            throw new InvalidDataException("Automatic updates require the official Herald repository.");
        var target = await TvDiscovery.ProbeHostAsync(tv, options.DefaultRestPort, options.DefaultHeraldPort,
            options.DefaultSdbPort, probeSdb: true, localLanAddresses: null, requiredApiVersion: null, ct: ct,
            sdbAuthKeyProvider: _sdbAuthKeyProvider).ConfigureAwait(false);
        if (target.HeraldInfo is not { } info ||
            string.IsNullOrWhiteSpace(target.Duid)) throw new IOException("Open Herald on the TV and check Developer Mode.");
        if (!Eligible(info, target.PlatformVersion))
            throw new InvalidDataException("Cannot verify the installed Herald and TV versions.");
        if (!ValidProfile(profile, target.Duid))
            throw new InvalidDataException("Select a valid signing profile that covers this TV.");
        return (target, info);
    }

    internal async Task ConfigureAsync(string tv, string profile, bool enabled, CancellationToken ct)
    {
        if (!IPAddress.TryParse(tv, out var address)) throw new ArgumentException("Select a TV IP address.");
        tv = (address.IsIPv4MappedToIPv6 ? address.MapToIPv4() : address).ToString();
        if (!enabled) { Remove(tv); return; }
        profile = CertificateProfileStore.ValidateProfileName(profile);
        string key = WebWizardServer.CanonicalizeTvLockKey(tv, options.DefaultSdbPort);
        if (!jobs.TryAdd(key, "enrollment")) throw new IOException("TV is busy.");
        try
        {
            var (device, info) = await InspectAsync(tv, profile, ct).ConfigureAwait(false);
            Enroll(tv, profile, device.Duid!, info, useDefault: false);
        }
        finally { jobs.TryRemove(key, out _); }
    }

    internal static string Candidate(HeraldTizenReleaseInfo release, string platform)
    {
        var match = Asset.Match(release.AssetName);
        if (!match.Success || !VersionPattern.IsMatch(match.Groups[1].Value) ||
            match.Groups[2].Success != HeraldReleaseClient.PrefersTizen40Package(platform) ||
            release.Sha256AssetName != release.AssetName + ".sha256" || string.IsNullOrWhiteSpace(release.Sha256DownloadUrl))
            throw new InvalidDataException("Missing verified receiver package for this TV.");
        return match.Groups[1].Value;
    }

    private async Task<TvSubscription> CheckAsync(TvSubscription r, DateTimeOffset now, CancellationToken ct)
    {
        var (device, info) = await InspectAsync(r.Tv, r.Profile, ct).ConfigureAwait(false);
        if (device.Duid != r.Duid || info.CertSha256 != r.Pin) throw new InvalidDataException("TV identity changed.");
        using var client = new HeraldReleaseClient(apiBaseUrl: options.ReleaseApiBaseUrl,
            allowLoopbackHttp: options.AllowLoopbackReleaseHttp);
        var release = await client.FetchLatestTizenReleaseAsync(ct: ct, targetTvPlatformVersion: device.PlatformVersion)
            .ConfigureAwait(false);
        string candidate = Candidate(release, device.PlatformVersion!);
        string floor = Version.Parse(info.Version!) > Version.Parse(r.Version) ? info.Version! : r.Version;
        if (Version.Parse(candidate) <= Version.Parse(floor)) return r with { Status = "current", Version = floor };
        bool waitWhileBusy = r.WaitingSince is not { } since || now.ToUnixTimeMilliseconds() - since < BusyLimit.TotalMilliseconds;
        // Older receivers don't report busy.
        if (waitWhileBusy && info.Busy == true) throw new TvShowingException();
        var install = new InstallOptions {
            TvIp = r.Tv, ProfileName = r.Profile, NoLaunch = true,
            SdbPort = options.DefaultSdbPort, RestPort = options.DefaultRestPort, HeraldPort = options.DefaultHeraldPort,
            HeraldProbeTimeout = TimeSpan.Zero,
            Automatic = new(r, info.Version!, candidate, release, () => Enabled(r), waitWhileBusy)
        };
        var result = await workflow.RunInstallAsync(install, ct: ct).ConfigureAwait(false);
        return result.Success && result.PackageVersion == candidate
            ? r with { Status = "updated", Version = candidate }
            : r with { Status = "attention" };
    }

    internal async Task RunDueAsync(DateTimeOffset now, CancellationToken ct)
    {
        TvSubscription[] snapshot;
        lock (_gate) snapshot = Read();
        foreach (var r in snapshot)
        {
            ct.ThrowIfCancellationRequested();
            if (r.Status == Disabled || r.NextCheck > now.ToUnixTimeMilliseconds()) continue;
            string key = WebWizardServer.CanonicalizeTvLockKey(r.Tv, options.DefaultSdbPort);
            if (!jobs.TryAdd(key, "automatic")) continue;
            try
            {
                if (!Enabled(r)) continue;
                TvSubscription next;
                try { next = await CheckAsync(r, now, ct).ConfigureAwait(false); }
                catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
                catch (TvShowingException) { next = r with { Status = "waiting" }; }
                catch (InvalidDataException) { next = r with { Status = "attention" }; }
                catch (Exception) { next = r with { Status = "retry" }; }
                next = next with { LastCheck = now.ToUnixTimeMilliseconds(),
                    WaitingSince = next.Status == "waiting" ? r.WaitingSince ?? now.ToUnixTimeMilliseconds()
                        : next.Status == "retry" ? r.WaitingSince : null,
                    NextCheck = (now + (next.Status == "waiting" ? BusyRetry
                        : TimeSpan.FromHours(next.Status == "retry" ? 1 : 24))).ToUnixTimeMilliseconds() };
                lock (_gate)
                {
                    var entries = Read();
                    if (entries.Any(x => x.Consent == r.Consent))
                        Write(entries.Select(x => x.Consent == r.Consent ? next : x));
                }
            }
            finally { jobs.TryRemove(key, out _); }
        }
    }

    internal async Task RunAsync(CancellationToken ct)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromMinutes(1));
        try
        {
            while (await timer.WaitForNextTickAsync(ct).ConfigureAwait(false))
            {
                try { await DiscoverExistingAsync(DateTimeOffset.UtcNow, ct).ConfigureAwait(false); }
                catch (Exception) when (!ct.IsCancellationRequested)
                {
                    Console.Error.WriteLine("Herald TV update discovery unavailable.");
                }
                try { await RunDueAsync(DateTimeOffset.UtcNow, ct).ConfigureAwait(false); }
                catch (Exception) when (!ct.IsCancellationRequested)
                {
                    Console.Error.WriteLine("Herald TV update schedule unavailable.");
                }
            }
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { }
    }
}
