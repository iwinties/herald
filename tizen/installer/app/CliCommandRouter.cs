using System.Globalization;
using System.Text.Json;
using System.Text.Json.Serialization;
using Herald.TizenInstaller.Cert;
using Herald.TizenInstaller.Sdb;
using Herald.TizenInstaller.Signing;

namespace Herald.TizenInstaller.App;

public sealed record CliRuntimeOptions
{
    public TextWriter Out { get; init; } = Console.Out;
    public TextWriter Error { get; init; } = Console.Error;
    public SamsungCertEndpoints? CertEndpoints { get; init; }
    public string? ReleaseApiBaseUrl { get; init; }
    public bool AllowLoopbackReleaseHttp { get; init; }
    public int? OAuthLoopbackPortOverride { get; init; }
    public TimeSpan HeraldProbeTimeout { get; init; } = TimeSpan.FromSeconds(8);
    public IReadOnlyList<string>? LocalLanIpsOverride { get; init; }
    public bool DisableBrowserLaunch { get; init; }
    public Action<Uri>? OnOAuthLoopbackListening { get; init; }
}

/// <summary>
/// Command-line router for <c>herald-tizen-installer</c> supporting standalone CLI usage
/// and starting the embedded Web Wizard server (<c>serve</c>).
/// </summary>
public static class CliCommandRouter
{
    public const string AppVersion = "0.1.8";
    public const string DefaultAppId = "co.tbrkr.herald.tv";
    public const string DefaultPackageId = "co.tbrkr.herald";

    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        WriteIndented = true,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
        Converters = { new JsonStringEnumConverter() }
    };

    public static string ResolveDefaultDataDir()
    {
        string? envDir = Environment.GetEnvironmentVariable("HERALD_TIZEN_DATA_DIR");
        if (!string.IsNullOrWhiteSpace(envDir))
        {
            return Path.GetFullPath(envDir.Trim());
        }

        if (File.Exists("/data/options.json"))
        {
            return "/data";
        }

        string home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        if (string.IsNullOrWhiteSpace(home))
        {
            home = Path.GetTempPath();
        }

        return Path.Combine(home, ".config", "herald-tizen-installer");
    }

    public static async Task<int> RunAsync(
        string[] args,
        CliRuntimeOptions? runtime = null,
        CancellationToken ct = default)
    {
        CliRuntimeOptions rt = runtime ?? new CliRuntimeOptions();
        if (args.Length == 0 || args[0] is "-h" or "--help" or "help")
        {
            PrintUsage(rt.Out);
            return 0;
        }

        if (args[0] is "-v" or "--version" or "version")
        {
            rt.Out.WriteLine($"herald-tizen-installer {AppVersion}");
            return 0;
        }

        string command = args[0].ToLowerInvariant();
        string[] rest = args.Skip(1).ToArray();

        try
        {
            return command switch
            {
                "scan" => await HandleScanAsync(rest, rt, ct).ConfigureAwait(false),
                "status" => await HandleStatusAsync(rest, rt, ct).ConfigureAwait(false),
                "cert" => await HandleCertAsync(rest, rt, ct).ConfigureAwait(false),
                "sign" => HandleSign(rest, rt),
                "install" => await HandleInstallAsync(rest, rt, isUpdate: false, ct).ConfigureAwait(false),
                "update" => await HandleInstallAsync(rest, rt, isUpdate: true, ct).ConfigureAwait(false),
                "launch" => await HandleLaunchAsync(rest, rt, ct).ConfigureAwait(false),
                "uninstall" => await HandleUninstallAsync(rest, rt, ct).ConfigureAwait(false),
                "serve" => await HandleServeAsync(rest, rt, ct).ConfigureAwait(false),
                _ => FailUnknownCommand(command, rt)
            };
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            rt.Error.WriteLine("Cancelled.");
            return 130;
        }
        catch (Exception ex)
        {
            rt.Error.WriteLine($"Error: {ex.Message}");
            return 1;
        }
    }

    private static int FailUnknownCommand(string command, CliRuntimeOptions rt)
    {
        rt.Error.WriteLine($"Unknown command '{command}'. Run 'herald-tizen-installer --help' for usage.");
        return 2;
    }

    private static async Task<int> HandleScanAsync(string[] args, CliRuntimeOptions rt, CancellationToken ct)
    {
        var opts = ParseArgs(args);
        double timeoutSec = ParseDouble(opts.GetOption("timeout"), 4.0, 1.0, 30.0);
        bool json = opts.HasFlag("json");
        int restPort = ParsePort(opts.GetOption("rest-port"), TvDiscovery.DefaultRestPort);
        int heraldPort = ParsePort(opts.GetOption("herald-port"), TvDiscovery.DefaultHeraldPort);
        int sdbPort = ParsePort(opts.GetOption("sdb-port"), TvDiscovery.DefaultSdbPort);
        string? requiredApi = opts.GetOption("required-api");
        string dataDir = opts.GetOption("data-dir") ?? ResolveDefaultDataDir();
        Func<SdbAuthKey> sdbAuth = SdbAuthKeyStore.CreateLazyProvider(dataDir);

        IReadOnlyList<string> hostIps = rt.LocalLanIpsOverride ?? TvDiscovery.GetLocalLanAddresses();
        IReadOnlyList<DiscoveredTv> tvs = await TvDiscovery.ScanAsync(
            TimeSpan.FromSeconds(timeoutSec),
            restPort,
            heraldPort,
            sdbPort,
            probeSdb: false,
            requiredApiVersion: requiredApi,
            ct: ct,
            sdbAuthKeyProvider: sdbAuth).ConfigureAwait(false);

        if (json)
        {
            rt.Out.WriteLine(JsonSerializer.Serialize(new { hostIps, tvs }, JsonOptions));
            return 0;
        }

        rt.Out.WriteLine($"Detected Host PC IP(s): {(hostIps.Count > 0 ? string.Join(", ", hostIps) : "(none)")}");
        if (tvs.Count == 0)
        {
            rt.Out.WriteLine("No Samsung Tizen TVs discovered on the local LAN.");
            return 0;
        }

        foreach (DiscoveredTv tv in tvs)
        {
            rt.Out.WriteLine($"- {tv.DisplayName} ({tv.Ip}) — {tv.Readiness.State}: {tv.Readiness.Summary}");
            if (!string.IsNullOrWhiteSpace(tv.Duid))
            {
                rt.Out.WriteLine($"    DUID: {tv.Duid}  Tizen: {tv.PlatformVersion ?? "unknown"}");
            }
            if (tv.HeraldInfo is not null)
            {
                rt.Out.WriteLine($"    Herald: v{tv.HeraldInfo.Version ?? "?"}  TLS: {tv.HeraldInfo.GroupedFingerprint}");
            }
        }

        return 0;
    }

    private static async Task<int> HandleStatusAsync(string[] args, CliRuntimeOptions rt, CancellationToken ct)
    {
        var opts = ParseArgs(args);
        string tvIp = RequireOption(opts, "tv");
        bool json = opts.HasFlag("json");
        int restPort = ParsePort(opts.GetOption("rest-port"), TvDiscovery.DefaultRestPort);
        int heraldPort = ParsePort(opts.GetOption("herald-port"), TvDiscovery.DefaultHeraldPort);
        int sdbPort = ParsePort(opts.GetOption("sdb-port"), TvDiscovery.DefaultSdbPort);
        string? requiredApi = opts.GetOption("required-api");
        string dataDir = opts.GetOption("data-dir") ?? ResolveDefaultDataDir();
        Func<SdbAuthKey> sdbAuth = SdbAuthKeyStore.CreateLazyProvider(dataDir);

        IReadOnlyList<string> hostIps = rt.LocalLanIpsOverride ?? TvDiscovery.GetLocalLanAddresses();
        DiscoveredTv tv = await TvDiscovery.ProbeHostAsync(
            tvIp,
            restPort,
            heraldPort,
            sdbPort,
            probeSdb: true,
            localLanAddresses: hostIps,
            requiredApiVersion: requiredApi,
            ct: ct,
            sdbAuthKeyProvider: sdbAuth).ConfigureAwait(false);

        if (json)
        {
            rt.Out.WriteLine(JsonSerializer.Serialize(new { hostIps, tv }, JsonOptions));
            return tv.Readiness.State == TvReadinessState.Unreachable ? 1 : 0;
        }

        rt.Out.WriteLine($"TV: {tv.DisplayName} ({tv.Ip})");
        rt.Out.WriteLine($"Readiness: {tv.Readiness.State} — {tv.Readiness.Summary}");
        if (tv.Duid is not null)
        {
            rt.Out.WriteLine($"DUID: {tv.Duid}");
        }
        if (tv.PlatformVersion is not null)
        {
            rt.Out.WriteLine($"Tizen OS: {tv.PlatformVersion}");
        }
        if (tv.HeraldInfo is not null)
        {
            rt.Out.WriteLine($"Herald Receiver: v{tv.HeraldInfo.Version ?? "?"} (TLS {tv.HeraldInfo.GroupedFingerprint})");
        }
        else if (tv.HeraldProbe is not null && tv.HeraldProbe.Outcome != HeraldProbeOutcome.Skipped)
        {
            rt.Out.WriteLine($"Herald Receiver: not responding on :{heraldPort} ({tv.HeraldProbe.Outcome})");
        }
        if (tv.Readiness.Instructions.Count > 0)
        {
            rt.Out.WriteLine("Next steps:");
            for (int i = 0; i < tv.Readiness.Instructions.Count; i++)
            {
                rt.Out.WriteLine($"  {i + 1}. {tv.Readiness.Instructions[i]}");
            }
        }

        return tv.Readiness.State == TvReadinessState.Unreachable ? 1 : 0;
    }

    private static async Task<int> HandleCertAsync(string[] args, CliRuntimeOptions rt, CancellationToken ct)
    {
        if (args.Length == 0)
        {
            rt.Error.WriteLine("Expected cert subcommand: status | login | capture | export | import");
            return 2;
        }

        string sub = args[0].ToLowerInvariant();
        string[] subArgs = args.Skip(1).ToArray();
        return sub switch
        {
            "status" => HandleCertStatus(subArgs, rt),
            "login" => await HandleCertLoginAsync(subArgs, rt, ct).ConfigureAwait(false),
            "capture" => await HandleCertCaptureAsync(subArgs, rt, ct).ConfigureAwait(false),
            "export" => HandleCertExport(subArgs, rt),
            "import" => HandleCertImport(subArgs, rt),
            _ => FailUnknownCommand($"cert {sub}", rt)
        };
    }

    private static int HandleCertStatus(string[] args, CliRuntimeOptions rt)
    {
        var opts = ParseArgs(args);
        string dataDir = opts.GetOption("data-dir") ?? ResolveDefaultDataDir();
        string profileName = opts.GetOption("profile") ?? "default";
        string? targetDuid = opts.GetOption("tv-duid") ?? opts.GetOption("duid");
        bool json = opts.HasFlag("json");

        var store = new CertificateProfileStore(dataDir);
        CertificateProfileMetadata? profile = store.Load(profileName);
        CertificateProfileStatus status = store.EvaluateStatus(profileName, targetDuid);

        if (json)
        {
            rt.Out.WriteLine(JsonSerializer.Serialize(new
            {
                profileName,
                status = status.ToString(),
                profile,
                allProfiles = store.List()
            }, JsonOptions));
            return 0;
        }

        if (profile is null)
        {
            rt.Out.WriteLine($"Profile '{profileName}': {status} (not yet provisioned).");
            return 0;
        }

        rt.Out.WriteLine($"Profile '{profile.Name}': {status}");
        rt.Out.WriteLine($"  Author:      {profile.AuthorName} (SHA-256 {profile.AuthorThumbprintSha256[..16]}...)");
        rt.Out.WriteLine($"  Email:       {profile.Email}");
        rt.Out.WriteLine($"  Privilege:   {profile.PrivilegeLevel}");
        rt.Out.WriteLine($"  DUIDs ({profile.Duids.Count}/{SamsungCertClient.MaxDuids}): {string.Join(", ", profile.Duids)}");
        rt.Out.WriteLine($"  Expires UTC: author={profile.AuthorNotAfterUtc:u}, distributor={profile.DistributorNotAfterUtc:u}");
        return 0;
    }

    private static async Task<int> HandleCertLoginAsync(string[] args, CliRuntimeOptions rt, CancellationToken ct)
    {
        var opts = ParseArgs(args);
        string dataDir = opts.GetOption("data-dir") ?? ResolveDefaultDataDir();
        string profileName = opts.GetOption("profile") ?? "default";
        string authorName = opts.GetOption("author-name") ?? "Herald";
        string? tvIp = opts.GetOption("tv");
        string? explicitDuid = opts.GetOption("duid");
        string? manualCallback = opts.GetOption("manual-callback");
        string? fallbackEmail = opts.GetOption("email");
        int sdbPort = ParsePort(opts.GetOption("sdb-port"), SdbClient.DefaultPort);
        bool json = opts.HasFlag("json");

        string privilegeRaw = (opts.GetOption("privilege") ?? "public").Trim();
        SamsungPrivilegeLevel privilege = privilegeRaw.Equals("partner", StringComparison.OrdinalIgnoreCase)
            ? SamsungPrivilegeLevel.Partner
            : privilegeRaw.Equals("public", StringComparison.OrdinalIgnoreCase)
                ? SamsungPrivilegeLevel.Public
                : throw new ArgumentException($"Invalid --privilege '{privilegeRaw}'. Expected 'public' or 'partner'.");

        string duid;
        if (!string.IsNullOrWhiteSpace(explicitDuid))
        {
            duid = explicitDuid.Trim();
        }
        else if (!string.IsNullOrWhiteSpace(tvIp))
        {
            Func<SdbAuthKey> sdbAuth = SdbAuthKeyStore.CreateLazyProvider(dataDir);
            await using var sdb = new SdbClient(tvIp.Trim(), sdbPort, authKeyProvider: sdbAuth);
            await sdb.ConnectAsync(ct).ConfigureAwait(false);
            duid = await sdb.GetDuidAsync(ct).ConfigureAwait(false);
        }
        else
        {
            throw new ArgumentException("Either --tv <ip> or --duid <duid> is required for 'cert login'.");
        }

        SamsungCertEndpoints endpoints = rt.CertEndpoints ?? SamsungCertEndpoints.FromEnvironment();
        var oauthFlow = new SamsungOAuthFlow(endpoints);

        SamsungOAuthResult oauthResult;
        if (!string.IsNullOrWhiteSpace(manualCallback))
        {
            oauthResult = SamsungOAuthFlow.ParseCallbackInput(manualCallback, fallbackEmail);
        }
        else
        {
            string authorizeUrl = oauthFlow.BuildAuthorizeUrl();
            if (!json)
            {
                rt.Out.WriteLine("Open this Samsung Account sign-in URL in your browser:");
                rt.Out.WriteLine($"  {authorizeUrl}");
                rt.Out.WriteLine("Waiting for automatic callback on http://127.0.0.1:4794/signin/callback (up to 5 minutes)...");
            }

            oauthResult = await oauthFlow.WaitForLoopbackCallbackAsync(
                TimeSpan.FromMinutes(5),
                overridePort: rt.OAuthLoopbackPortOverride,
                fallbackEmail: fallbackEmail,
                onListening: null,
                ct: ct).ConfigureAwait(false);
        }

        using var http = SamsungCertEndpoints.CreateSafeHttpClient(TimeSpan.FromSeconds(45));
        string? resolvedEmail = string.IsNullOrWhiteSpace(oauthResult.Email) ? fallbackEmail : oauthResult.Email;
        if (string.IsNullOrWhiteSpace(resolvedEmail))
        {
            resolvedEmail = await oauthFlow.TryFetchProfileEmailAsync(
                oauthResult.AccessToken,
                oauthResult.UserId,
                http,
                ct).ConfigureAwait(false);
        }

        bool allowAuthorRotation = opts.HasFlag("rotate-author");
        var store = new CertificateProfileStore(dataDir);
        var caStore = new SamsungCaStore(endpoints);
        var certClient = new SamsungCertClient(http, endpoints);

        CertificateProfileMetadata meta = await store.ProvisionOrExpandAsync(
            profileName,
            oauthResult,
            authorName,
            new[] { duid },
            privilege,
            certClient,
            caStore,
            http,
            fallbackEmail: resolvedEmail,
            ct: ct,
            allowAuthorRotation: allowAuthorRotation).ConfigureAwait(false);

        if (json)
        {
            rt.Out.WriteLine(JsonSerializer.Serialize(meta, JsonOptions));
        }
        else
        {
            rt.Out.WriteLine($"Certificate profile '{meta.Name}' saved (covers {meta.Duids.Count}/{SamsungCertClient.MaxDuids} TVs: {string.Join(", ", meta.Duids)}).");
            rt.Out.WriteLine($"Author thumbprint: {meta.AuthorThumbprintSha256}");
        }

        return 0;
    }

    private static async Task<int> HandleCertCaptureAsync(string[] args, CliRuntimeOptions rt, CancellationToken ct)
    {
        var opts = ParseArgs(args);
        double timeoutSec = ParseDouble(opts.GetOption("timeout"), 300.0, 5.0, 900.0);
        bool noOpen = opts.HasFlag("no-open") || rt.DisableBrowserLaunch;
        bool printPayload = opts.HasFlag("print");
        bool json = opts.HasFlag("json");

        SamsungCertEndpoints endpoints = rt.CertEndpoints ?? SamsungCertEndpoints.FromEnvironment();
        var oauthFlow = new SamsungOAuthFlow(endpoints);
        string authorizeUrl = oauthFlow.BuildAuthorizeUrl();

        if (!json)
        {
            rt.Out.WriteLine("Waiting for Samsung sign-in on http://127.0.0.1:4794/signin/callback...");
            rt.Out.WriteLine("Sign in with your Samsung account in your browser (or open this link):");
            rt.Out.WriteLine($"  {authorizeUrl}");
        }

        SamsungOAuthResult oauthResult = await oauthFlow.WaitForLoopbackCallbackAsync(
            TimeSpan.FromSeconds(timeoutSec),
            overridePort: rt.OAuthLoopbackPortOverride,
            fallbackEmail: null,
            onListening: uri =>
            {
                rt.OnOAuthLoopbackListening?.Invoke(uri);
                if (!noOpen)
                {
                    TryOpenBrowser(authorizeUrl);
                }
            },
            ct: ct,
            successHtmlFactory: BuildCaptureSuccessHtml).ConfigureAwait(false);

        string payloadJson = SerializeCapturedOAuthPayload(oauthResult);
        if (json)
        {
            rt.Out.WriteLine(payloadJson);
        }
        else if (printPayload)
        {
            rt.Out.WriteLine("Samsung sign-in captured. Paste this response into Gladys or Home Assistant (keep it private):");
            rt.Out.WriteLine(payloadJson);
        }
        else
        {
            rt.Out.WriteLine("Samsung sign-in captured. Copy the response from the browser tab and paste it into Gladys or Home Assistant.");
        }

        return 0;
    }

    private static readonly JsonSerializerOptions CapturePayloadJsonOptions = new()
    {
        Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping
    };

    private static string SerializeCapturedOAuthPayload(SamsungOAuthResult result)
    {
        var payload = new Dictionary<string, object>
        {
            ["access_token"] = result.AccessToken,
            ["userId"] = result.UserId
        };
        if (!string.IsNullOrWhiteSpace(result.Email))
        {
            payload["inputEmailID"] = result.Email;
        }
        if (result.ExpiresInSeconds.HasValue)
        {
            payload["expires_in"] = result.ExpiresInSeconds.Value;
        }

        return JsonSerializer.Serialize(payload, CapturePayloadJsonOptions);
    }

    private static string BuildCaptureSuccessHtml(SamsungOAuthResult result)
    {
        string encodedPayload = System.Net.WebUtility.HtmlEncode(SerializeCapturedOAuthPayload(result));
        return
            "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<title>Herald Samsung Sign-In</title>" +
            "<style>body{font-family:system-ui,-apple-system,sans-serif;max-width:560px;margin:48px auto;padding:0 16px;color:#111;line-height:1.5}" +
            "textarea{width:100%;height:110px;font-family:ui-monospace,monospace;font-size:12px;padding:10px;border:1px solid #ccc;border-radius:8px;box-sizing:border-box}" +
            "button{margin-top:12px;padding:10px 18px;font-size:15px;font-weight:600;border:0;border-radius:8px;background:#111;color:#fff;cursor:pointer}" +
            ".note{margin-top:12px;color:#555;font-size:14px}</style></head><body>" +
            "<h1>Samsung sign-in ready</h1>" +
            "<p>Copy the text below and paste it into <strong>Herald Installer</strong> in Gladys or Home Assistant, then close this tab.</p>" +
            $"<textarea id=\"payload\" readonly onclick=\"this.select()\">{encodedPayload}</textarea>" +
            "<div><button id=\"copyBtn\" type=\"button\">Copy sign-in response</button> <span id=\"status\"></span></div>" +
            "<p class=\"note\">Keep this text private. It is a temporary Samsung sign-in response used once to create your TV certificate.</p>" +
            "<script>" +
            "document.getElementById('copyBtn').addEventListener('click',function(){" +
            "var el=document.getElementById('payload'),st=document.getElementById('status');" +
            "el.focus();el.select();" +
            "function fallbackCopy(){var ok=false;try{ok=document.execCommand('copy');}catch(_){ok=false;}" +
            "st.textContent=ok?'Copied!':'Select the box and press Ctrl+C (or Cmd+C) to copy.';}" +
            "if(navigator.clipboard&&navigator.clipboard.writeText){" +
            "navigator.clipboard.writeText(el.value).then(function(){st.textContent='Copied!';},fallbackCopy);" +
            "}else{fallbackCopy();}" +
            "});</script></body></html>";
    }

    private static void TryOpenBrowser(string url)
    {
        try
        {
            if (OperatingSystem.IsWindows())
            {
                System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo
                {
                    FileName = url,
                    UseShellExecute = true
                });
            }
            else if (OperatingSystem.IsMacOS())
            {
                System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo("open", url)
                {
                    UseShellExecute = false
                });
            }
            else if (OperatingSystem.IsLinux())
            {
                System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo("xdg-open", url)
                {
                    UseShellExecute = false
                });
            }
        }
        catch
        {
            // Headless environments fall back cleanly to the printed URL.
        }
    }

    private static int HandleCertExport(string[] args, CliRuntimeOptions rt)
    {
        var opts = ParseArgs(args);
        string dataDir = opts.GetOption("data-dir") ?? ResolveDefaultDataDir();
        string profileName = opts.GetOption("profile") ?? "default";
        string outZip = RequireOption(opts, "out");

        var store = new CertificateProfileStore(dataDir);
        store.ExportBackupZip(profileName, outZip);
        rt.Out.WriteLine($"Exported certificate profile '{profileName}' backup to {Path.GetFullPath(outZip)}");
        return 0;
    }

    private static int HandleCertImport(string[] args, CliRuntimeOptions rt)
    {
        var opts = ParseArgs(args);
        string dataDir = opts.GetOption("data-dir") ?? ResolveDefaultDataDir();
        string file = RequireOption(opts, "file");
        bool overwrite = opts.HasFlag("overwrite");

        var store = new CertificateProfileStore(dataDir);
        CertificateProfileMetadata meta = store.ImportBackupZip(file, overwrite);
        rt.Out.WriteLine($"Imported certificate profile '{meta.Name}' (covers {meta.Duids.Count} TV(s): {string.Join(", ", meta.Duids)}).");
        return 0;
    }

    private static int HandleSign(string[] args, CliRuntimeOptions rt)
    {
        var opts = ParseArgs(args);
        string inputPath = opts.GetOption("in") ?? (opts.Positionals.Count > 0 ? opts.Positionals[0] : string.Empty);
        if (string.IsNullOrWhiteSpace(inputPath))
        {
            throw new ArgumentException("Unsigned package path is required: sign <unsigned.tpk> -o <signed.tpk>");
        }

        string outputPath = opts.GetOption("o") ?? opts.GetOption("out") ?? string.Empty;
        if (string.IsNullOrWhiteSpace(outputPath))
        {
            throw new ArgumentException("Output signed package path is required (-o <signed.tpk>).");
        }

        string dataDir = opts.GetOption("data-dir") ?? ResolveDefaultDataDir();
        string profileName = opts.GetOption("profile") ?? "default";
        string? expectedDuid = opts.GetOption("duid");
        bool json = opts.HasFlag("json");

        var store = new CertificateProfileStore(dataDir);
        CertificateProfileMetadata? meta = store.Load(profileName);
        if (meta is null)
        {
            throw new InvalidOperationException($"Certificate profile '{profileName}' does not exist in '{dataDir}'.");
        }

        string fullInputPath = Path.GetFullPath(inputPath);
        string fullOutputPath = Path.GetFullPath(outputPath);
        if (!File.Exists(fullInputPath))
        {
            throw new FileNotFoundException($"Unsigned package file not found: '{fullInputPath}'.", fullInputPath);
        }

        string passphrase = store.ReadPassphrase(profileName);
        string destDir = Path.GetDirectoryName(fullOutputPath) ?? ".";
        Directory.CreateDirectory(destDir);
        string stagingPath = Path.Combine(destDir, $".{Path.GetFileName(fullOutputPath)}.{Guid.NewGuid():N}.staging.tmp");

        TizenPackageInfo signedInfo;
        TizenSignatureVerificationResult verify;
        try
        {
            signedInfo = TizenXmlDsigSigner.SignPackage(
                fullInputPath,
                stagingPath,
                store.GetAuthorP12Path(profileName),
                passphrase,
                store.GetDistributorP12Path(profileName),
                passphrase);

            verify = TizenSignatureVerifier.VerifyPackage(stagingPath, expectedDuid);
            if (!verify.IsValid || !verify.CoversExpectedDuid)
            {
                throw new InvalidDataException($"Signed package failed self-verification: {string.Join("; ", verify.Errors)}");
            }

            File.Move(stagingPath, fullOutputPath, overwrite: true);
        }
        finally
        {
            try
            {
                if (File.Exists(stagingPath))
                {
                    File.Delete(stagingPath);
                }
            }
            catch
            {
                // Best-effort staging cleanup; never deletes fullInputPath or existing fullOutputPath.
            }
        }

        if (json)
        {
            rt.Out.WriteLine(JsonSerializer.Serialize(new
            {
                outputPath = Path.GetFullPath(outputPath),
                package = signedInfo,
                verification = verify
            }, JsonOptions));
        }
        else
        {
            rt.Out.WriteLine($"Signed {signedInfo.PackageId} v{signedInfo.Version} -> {Path.GetFullPath(outputPath)}");
            rt.Out.WriteLine($"Verified {verify.VerifiedPayloadEntryCount} entries; DUIDs: {string.Join(", ", verify.DistributorDuids)}");
        }

        return 0;
    }

    private static async Task<int> HandleInstallAsync(
        string[] args,
        CliRuntimeOptions rt,
        bool isUpdate,
        CancellationToken ct)
    {
        var opts = ParseArgs(args);
        string tvIp = RequireOption(opts, "tv");
        string dataDir = opts.GetOption("data-dir") ?? ResolveDefaultDataDir();
        string profileName = opts.GetOption("profile") ?? "default";
        string? localTpk = isUpdate ? null : opts.GetOption("tpk");
        string? tag = opts.GetOption("tag");
        string? expectedSha256 = null;
        if (opts.HasOptionOrFlag("sha256"))
        {
            expectedSha256 = opts.GetOption("sha256");
            if (string.IsNullOrWhiteSpace(expectedSha256))
            {
                throw new ArgumentException("Option '--sha256' requires a 64-character hexadecimal SHA-256 digest.");
            }
            expectedSha256 = InstallerWorkflow.NormalizeSha256Hex(expectedSha256);
        }
        bool noLaunch = opts.HasFlag("no-launch");
        bool reinstallOnMismatch = opts.HasFlag("reinstall-on-mismatch");
        bool enableBootstrap = opts.HasFlag("bootstrap");
        string? bootstrapClient = opts.GetOption("bootstrap-client");
        bool json = opts.HasFlag("json");
        int sdbPort = ParsePort(opts.GetOption("sdb-port"), SdbClient.DefaultPort);
        int restPort = ParsePort(opts.GetOption("rest-port"), TvDiscovery.DefaultRestPort);
        int heraldPort = ParsePort(opts.GetOption("herald-port"), TvDiscovery.DefaultHeraldPort);

        (string owner, string repo) = ParseOwnerRepo(opts.GetOption("repo"));

        var store = new CertificateProfileStore(dataDir);
        var workflow = new InstallerWorkflow(
            store,
            releaseClientFactory: () => new HeraldReleaseClient(
                apiBaseUrl: rt.ReleaseApiBaseUrl,
                allowLoopbackHttp: rt.AllowLoopbackReleaseHttp));

        var installOptions = new InstallOptions
        {
            TvIp = tvIp,
            ProfileName = profileName,
            LocalTpkPath = localTpk,
            ReleaseOwner = owner,
            ReleaseRepo = repo,
            ReleaseTag = tag,
            ExpectedSha256 = expectedSha256,
            NoLaunch = noLaunch,
            ReinstallOnAuthorMismatch = reinstallOnMismatch,
            EnableBootstrap = enableBootstrap,
            BootstrapClient = bootstrapClient,
            SdbPort = sdbPort,
            RestPort = restPort,
            HeraldPort = heraldPort,
            HeraldProbeTimeout = rt.HeraldProbeTimeout
        };

        InstallResult result = await workflow.RunInstallAsync(
            installOptions,
            onProgress: json ? null : evt => rt.Out.WriteLine($"[{evt.Percent,3}%] ({evt.Stage}) {evt.Message}"),
            ct: ct).ConfigureAwait(false);

        if (json)
        {
            rt.Out.WriteLine(JsonSerializer.Serialize(result, JsonOptions));
        }
        else if (result.Success && !string.IsNullOrEmpty(result.BootstrapSecret))
        {
            rt.Out.WriteLine();
            rt.Out.WriteLine($"One-time remote pairing secret (expires in {result.BootstrapExpiresInSeconds ?? 600}s; valid only before first pairing):");
            rt.Out.WriteLine($"  Secret:      {result.BootstrapSecret}");
            if (!string.IsNullOrWhiteSpace(result.BootstrapClient))
            {
                rt.Out.WriteLine($"  Client:      {result.BootstrapClient}");
            }
            if (result.HeraldInfo is not null)
            {
                rt.Out.WriteLine($"  Fingerprint: {result.HeraldInfo.GroupedFingerprint}");
            }
            rt.Error.WriteLine("Note: keep this secret out of logs; paste it into Home Assistant's Pairing secret field.");
        }
        else if (result.Success && result.HeraldInfo is null && !string.IsNullOrWhiteSpace(result.Diagnostics?.Summary))
        {
            rt.Out.WriteLine($"Diagnostics: {result.Diagnostics.Summary}");
        }
        else if (!result.Success)
        {
            rt.Error.WriteLine($"Install failed ({result.Blocker ?? "Error"}): {result.Error}");
            if (!string.IsNullOrWhiteSpace(result.Guidance))
            {
                rt.Error.WriteLine($"Guidance: {result.Guidance}");
            }
            if (!string.IsNullOrWhiteSpace(result.Diagnostics?.Summary))
            {
                rt.Error.WriteLine($"Diagnostics: {result.Diagnostics.Summary}");
            }
        }

        return result.Success ? 0 : 1;
    }

    private static async Task<int> HandleLaunchAsync(string[] args, CliRuntimeOptions rt, CancellationToken ct)
    {
        var opts = ParseArgs(args);
        string tvIp = RequireOption(opts, "tv");
        string appId = opts.GetOption("app-id") ?? DefaultAppId;
        int sdbPort = ParsePort(opts.GetOption("sdb-port"), SdbClient.DefaultPort);
        string dataDir = opts.GetOption("data-dir") ?? ResolveDefaultDataDir();
        Func<SdbAuthKey> sdbAuth = SdbAuthKeyStore.CreateLazyProvider(dataDir);
        bool json = opts.HasFlag("json");

        await using var sdb = new SdbClient(tvIp, sdbPort, authKeyProvider: sdbAuth);
        await sdb.ConnectAsync(ct).ConfigureAwait(false);
        int? pid = await sdb.LaunchAppAsync(appId, ct).ConfigureAwait(false);

        if (json)
        {
            rt.Out.WriteLine(JsonSerializer.Serialize(new { success = true, tvIp, appId, pid }, JsonOptions));
        }
        else
        {
            rt.Out.WriteLine(pid.HasValue
                ? $"Launched {appId} on {tvIp} (PID {pid.Value})."
                : $"Launched {appId} on {tvIp}.");
        }

        return 0;
    }

    private static async Task<int> HandleUninstallAsync(string[] args, CliRuntimeOptions rt, CancellationToken ct)
    {
        var opts = ParseArgs(args);
        string tvIp = RequireOption(opts, "tv");
        string pkgId = opts.GetOption("pkg-id") ?? DefaultPackageId;
        int sdbPort = ParsePort(opts.GetOption("sdb-port"), SdbClient.DefaultPort);
        string dataDir = opts.GetOption("data-dir") ?? ResolveDefaultDataDir();
        Func<SdbAuthKey> sdbAuth = SdbAuthKeyStore.CreateLazyProvider(dataDir);
        bool json = opts.HasFlag("json");

        await using var sdb = new SdbClient(tvIp, sdbPort, authKeyProvider: sdbAuth);
        await sdb.ConnectAsync(ct).ConfigureAwait(false);
        SdbInstallResult result = await sdb.UninstallPackageAsync(pkgId, cancellationToken: ct).ConfigureAwait(false);

        if (json)
        {
            rt.Out.WriteLine(JsonSerializer.Serialize(new { tvIp, packageId = pkgId, result }, JsonOptions));
        }
        else
        {
            rt.Out.WriteLine(result.Success
                ? $"Uninstalled {pkgId} from {tvIp}."
                : $"Failed to uninstall {pkgId}: {result.UserGuidance}");
        }

        return result.Success ? 0 : 1;
    }

    private static async Task<int> HandleServeAsync(string[] args, CliRuntimeOptions rt, CancellationToken ct)
    {
        var opts = ParseArgs(args);
        bool ingress = opts.HasFlag("ingress");
        string bind = opts.GetOption("bind") ?? (ingress ? "0.0.0.0" : "127.0.0.1");
        int port = ParsePort(opts.GetOption("port"), ingress ? 8099 : 8799);
        string dataDir = opts.GetOption("data-dir") ?? ResolveDefaultDataDir();
        string logLevel = ResolveLogLevel(opts.GetOption("log-level"));
        (string owner, string repo) = ParseOwnerRepo(opts.GetOption("repo"));

        var wizardOptions = new WebWizardOptions
        {
            BindAddress = bind,
            Port = port,
            DataDir = dataDir,
            IngressMode = ingress,
            LogLevel = logLevel,
            DefaultReleaseOwner = owner,
            DefaultReleaseRepo = repo,
            CertEndpoints = rt.CertEndpoints ?? SamsungCertEndpoints.FromEnvironment(),
            ReleaseApiBaseUrl = rt.ReleaseApiBaseUrl,
            AllowLoopbackReleaseHttp = rt.AllowLoopbackReleaseHttp,
            OAuthLoopbackPortOverride = rt.OAuthLoopbackPortOverride,
            HeraldProbeTimeout = rt.HeraldProbeTimeout,
            LocalLanIpsOverride = rt.LocalLanIpsOverride
        };

        await using var server = new WebWizardServer(wizardOptions);
        server.Start();
        rt.Out.WriteLine($"Herald Tizen Installer Web Wizard listening on {server.BaseUrl} (mode: {(ingress ? "ha_ingress" : "standalone")}, data: {dataDir})");

        using var stopCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        ConsoleCancelEventHandler handler = (_, e) =>
        {
            e.Cancel = true;
            stopCts.Cancel();
        };
        Console.CancelKeyPress += handler;
        try
        {
            await Task.Delay(Timeout.InfiniteTimeSpan, stopCts.Token).ConfigureAwait(false);
        }
        catch (OperationCanceledException)
        {
            // Clean shutdown.
        }
        finally
        {
            Console.CancelKeyPress -= handler;
        }

        return 0;
    }

    internal static (string Owner, string Repo) ParseOwnerRepo(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw))
        {
            return (HeraldReleaseClient.DefaultOwner, HeraldReleaseClient.DefaultRepo);
        }

        string[] parts = raw.Trim().Split('/', StringSplitOptions.RemoveEmptyEntries);
        if (parts.Length != 2)
        {
            throw new ArgumentException($"Invalid --repo '{raw}'. Expected '<owner>/<repo>'.");
        }

        return (parts[0], parts[1]);
    }

    private static string RequireOption(ParsedArgs opts, string name)
    {
        string? value = opts.GetOption(name);
        if (string.IsNullOrWhiteSpace(value))
        {
            throw new ArgumentException($"Missing required option --{name}.");
        }

        return value.Trim();
    }

    private static int ParsePort(string? raw, int defaultPort)
    {
        if (string.IsNullOrWhiteSpace(raw))
        {
            return defaultPort;
        }

        if (!int.TryParse(raw.Trim(), NumberStyles.None, CultureInfo.InvariantCulture, out int port) ||
            port is < 1 or > 65535)
        {
            throw new ArgumentException($"Invalid port '{raw}'. Expected 1..65535.");
        }

        return port;
    }

    private static double ParseDouble(string? raw, double defaultValue, double min, double max)
    {
        if (string.IsNullOrWhiteSpace(raw))
        {
            return defaultValue;
        }

        if (!double.TryParse(raw.Trim(), NumberStyles.Float, CultureInfo.InvariantCulture, out double value) ||
            value < min || value > max)
        {
            throw new ArgumentException($"Invalid numeric value '{raw}' (expected {min}..{max}).");
        }

        return value;
    }

    private static ParsedArgs ParseArgs(string[] args)
    {
        var options = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        var flags = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var positionals = new List<string>();

        for (int i = 0; i < args.Length; i++)
        {
            string arg = args[i];
            if (arg == "--")
            {
                for (int j = i + 1; j < args.Length; j++)
                {
                    positionals.Add(args[j]);
                }
                break;
            }

            if (arg.StartsWith("--", StringComparison.Ordinal) && arg.Length > 2)
            {
                string body = arg[2..];
                int eq = body.IndexOf('=');
                if (eq > 0)
                {
                    options[body[..eq]] = body[(eq + 1)..];
                }
                else if (IsBooleanFlag(body))
                {
                    flags.Add(body);
                }
                else if (i + 1 < args.Length && !args[i + 1].StartsWith("--", StringComparison.Ordinal))
                {
                    options[body] = args[++i];
                }
                else
                {
                    flags.Add(body);
                }
            }
            else if (arg == "-o" && i + 1 < args.Length)
            {
                options["o"] = args[++i];
            }
            else
            {
                positionals.Add(arg);
            }
        }

        return new ParsedArgs(options, flags, positionals);
    }

    private static string ResolveLogLevel(string? cliOption)
    {
        string raw = (cliOption ?? Environment.GetEnvironmentVariable("HERALD_TIZEN_LOG_LEVEL") ?? "info").Trim().ToLowerInvariant();
        return raw is "debug" or "info" or "warning" or "error" ? raw : "info";
    }

    private static bool IsBooleanFlag(string name) =>
        name.Equals("json", StringComparison.OrdinalIgnoreCase) ||
        name.Equals("no-launch", StringComparison.OrdinalIgnoreCase) ||
        name.Equals("no-open", StringComparison.OrdinalIgnoreCase) ||
        name.Equals("print", StringComparison.OrdinalIgnoreCase) ||
        name.Equals("reinstall-on-mismatch", StringComparison.OrdinalIgnoreCase) ||
        name.Equals("bootstrap", StringComparison.OrdinalIgnoreCase) ||
        name.Equals("overwrite", StringComparison.OrdinalIgnoreCase) ||
        name.Equals("rotate-author", StringComparison.OrdinalIgnoreCase) ||
        name.Equals("ingress", StringComparison.OrdinalIgnoreCase);

    private static void PrintUsage(TextWriter output)
    {
        output.WriteLine($"""
            herald-tizen-installer {AppVersion} - Samsung Tizen sideload installer for Herald

            Usage:
              herald-tizen-installer scan [--timeout 4] [--json]
              herald-tizen-installer status --tv <ip> [--json]
              herald-tizen-installer cert status [--profile default] [--tv-duid <duid>] [--json]
              herald-tizen-installer cert login --tv <ip> [--profile default] [--author-name Herald]
                                                [--privilege public|partner] [--manual-callback <payload>] [--email <email>]
              herald-tizen-installer cert capture [--no-open] [--print] [--json] [--timeout 300]
              herald-tizen-installer cert export --profile default --out <backup.zip>
              herald-tizen-installer cert import --file <backup.zip> [--overwrite]
              herald-tizen-installer sign <unsigned.tpk> -o <signed.tpk> [--profile default] [--duid <duid>]
              herald-tizen-installer install --tv <ip> [--tpk <path> | --repo <owner/repo> --tag <tag>]
                                             [--profile default] [--no-launch] [--reinstall-on-mismatch]
                                             [--bootstrap [--bootstrap-client <name>]]
              herald-tizen-installer update --tv <ip> [--repo <owner/repo>] [--profile default]
                                            [--bootstrap [--bootstrap-client <name>]]
              herald-tizen-installer launch --tv <ip> [--app-id {DefaultAppId}]
              herald-tizen-installer uninstall --tv <ip> [--pkg-id {DefaultPackageId}]
              herald-tizen-installer serve [--bind 127.0.0.1] [--port 8799] [--data-dir <dir>] [--ingress]

            In-place updates and removal
              Removing Herald with uninstall or --reinstall-on-mismatch can erase this TV's original Free limits, settings and pairings.
              Update in place with your original Author certificate profile to keep them.
              By default, an Author certificate mismatch ([118, -22]) stops and leaves the existing TV app intact.
            """);
    }

    private sealed class ParsedArgs(
        Dictionary<string, string> options,
        HashSet<string> flags,
        List<string> positionals)
    {
        public IReadOnlyList<string> Positionals => positionals;

        public string? GetOption(string name) =>
            options.TryGetValue(name, out string? v) ? v : null;

        public bool HasOptionOrFlag(string name) =>
            options.ContainsKey(name) || flags.Contains(name);

        public bool HasFlag(string name) =>
            flags.Contains(name) ||
            (options.TryGetValue(name, out string? v) && v.Equals("true", StringComparison.OrdinalIgnoreCase));
    }
}
