using System.Collections.Concurrent;
using System.IO.Compression;
using System.Net;
using System.Net.Http.Headers;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Herald.TizenInstaller.Cert;
using Herald.TizenInstaller.Cert.Tests;
using Herald.TizenInstaller.Sdb;
using Herald.TizenInstaller.Sdb.Tests;
using Herald.TizenInstaller.Signing;

namespace Herald.TizenInstaller.App.Tests;

public static class AppAndWizardTests
{
    public static async Task<int> RunAllAsync()
    {
        var tests = new (string Name, Func<Task> Run)[]
        {
            ("AutomaticUpdates_EnrollmentIdentityPrereleaseAndSchedule", TestAutomaticUpdatesAsync),
            ("WebWizard_ExpiredAuthorCertificateAsksFirst", TestAuthorRotationAsync),
            ("CLI_StatusCertLoginExportImportSignLaunchUninstall", TestCliLifecycleAsync),
            ("CLI_InstallFromMockGitHubReleaseAndLocalTpk", TestCliInstallFlowsAsync),
            ("Workflow_AuthorMismatchRetryAndTvTooOldAndMissingDuid", TestWorkflowBlockersAndRetryAsync),
            ("WebWizard_EmbeddedAssetsIngressRelativeUrlsAndZeroCdn", TestWebWizardEmbeddedAssetsAsync),
            ("WebWizard_CsrfHeaderAndIngressIpAllowlistEnforcement", TestWebWizardSecurityGuardsAsync),
            ("WebWizard_FullFourStepFlowLoopbackOAuthCertBackupAndUploads", TestWebWizardFullFlowAsync),
            ("HaAddon_StructureYamlContextAuditAndIconByteIdentity", TestHaAddonArtifactsAsync),
            ("ReviewRegressions_SecuritySigningWorkflowWizardAndUpload", TestReviewRegressionsAsync),
            ("Workflow_Tizen4DeviceProfilePermitToInstallAndGuard", TestTizen4DeviceProfileWorkflowAsync),
            ("Workflow_DualReleaseAutoSelectionTizen40And90", TestDualReleaseAutoSelectionAsync),
            ("BootstrapProvisioning_CliWorkflowAndWizardOneTimeRead", TestBootstrapProvisioningCliWorkflowAndWizardAsync),
            ("RemovalWarnings_MismatchOptInCliHelpAndInPlaceUpdates", TestRemovalWarningsAndNonDestructiveUpdatesAsync),
            ("SdbHardening_AuthEnrollmentReuseLazyKeyAndRtlProbeAsync", SdbHardening_AuthEnrollmentReuseLazyKeyAndRtlProbeAsync),
            ("RemoteOAuth_CertCaptureBareUrlErrorCopyAsCurlAndIngressLoopback", TestRemoteOAuthCaptureBareUrlAndIngressLoopbackAsync),
            ("InstallDiagnostics_LivenessRecheckSummaryPrivacyAndNoLaunchGuard", TestInstallDiagnosticsAndLivenessAsync),
        };

        int passed = 0;
        int failed = 0;

        Console.WriteLine("Running Herald.TizenInstaller.App.Tests...");
        foreach (var (name, run) in tests)
        {
            try
            {
                await run().ConfigureAwait(false);
                Console.WriteLine($"  PASS {name}");
                passed++;
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine($"  FAIL {name}: {ex}");
                failed++;
            }
        }

        Console.WriteLine($"Summary: {passed} passed, {failed} failed ({tests.Length} total).");
        return failed == 0 ? 0 : 1;
    }

    private static async Task TestAuthorRotationAsync()
    {
        using var env = new TempTestDir();
        await using var cert = new MockSamsungCertServer();
        string data = Path.Combine(env.Dir, "data");
        await ProvisionProfileAsync(data, "default", "TESTDUID0001", cert).ConfigureAwait(false);
        int port = MockSamsungCertServer.AllocateFreePort();
        await using var server = new WebWizardServer(new WebWizardOptions
        {
            Port = 0, DataDir = data, OAuthLoopbackPortOverride = port,
            CertEndpoints = cert.CreateEndpoints($"http://localhost:{port}/signin/callback")
        });
        server.Start();
        using var http = new HttpClient();
        using var start = await PostWizardJsonAsync(http, $"{server.BaseUrl}/api/oauth/start", new { mode = "loopback" }).ConfigureAwait(false);
        string flowId = start.RootElement.GetProperty("flowId").GetString()!;
        (await http.GetAsync($"http://127.0.0.1:{port}/signin/callback?access_token=TOK_ROTATE&userId=u1&inputEmailID=a%40b.com").ConfigureAwait(false)).Dispose();
        for (int i = 0; i < 40 && !(await http.GetStringAsync($"{server.BaseUrl}/api/oauth/status?flowId={flowId}").ConfigureAwait(false))
            .Contains("\"captured\"", StringComparison.Ordinal); i++) await Task.Delay(50).ConfigureAwait(false);

        string author = new CertificateProfileStore(data).GetAuthorP12Path("default");
        File.WriteAllText(author, "damaged");
        string url = $"{server.BaseUrl}/api/oauth/complete";
        using (var refused = await PostWizardJsonAsync(http, url, new { duid = "TESTDUID0001", flowId }, HttpStatusCode.Conflict).ConfigureAwait(false))
        {
            AssertEqual("author_rotation_required", refused.RootElement.GetProperty("code").GetString(), "The wizard has to ask");
        }
        AssertEqual("damaged", File.ReadAllText(author), "Nothing is replaced before the answer");
        using (var done = await PostWizardJsonAsync(http, url, new { duid = "TESTDUID0001", flowId, allowAuthorRotation = true }).ConfigureAwait(false))
        {
            AssertEqual("Valid", done.RootElement.GetProperty("status").GetString(), "The same sign-in creates the new certificate");
        }
        string js = await http.GetStringAsync($"{server.BaseUrl}/app.js").ConfigureAwait(false);
        AssertTrue(js.Contains("author_rotation_required", StringComparison.Ordinal) && js.Contains("confirm(ROTATION_WARNING)", StringComparison.Ordinal),
            "The wizard asks before it replaces the author certificate");
    }

    private static async Task TestCliLifecycleAsync()
    {
        using var env = new TempTestDir();
        await using var sdbd = new MockSdbdServer();
        await using var certServer = new MockSamsungCertServer();
        await using var restServer = new MockTvRestServer("QN65TEST", developerMode: "1", developerIp: "10.0.50.10");
        await using var heraldServer = new MockHeraldHttpsServer("0.5.0");

        string dataDir = Path.Combine(env.Dir, "data");
        string unsignedTpk = CreateSyntheticHeraldTpk(Path.Combine(env.Dir, "HeraldReceiver-0.5.0-unsigned.tpk"));

        // 1. status --tv 127.0.0.1 --json
        var (statusCode, statusOut, statusErr) = await RunCliAsync(
            new[]
            {
                "status", "--tv", "127.0.0.1",
                "--rest-port", restServer.Port.ToString(),
                "--herald-port", heraldServer.Port.ToString(),
                "--sdb-port", sdbd.Port.ToString(),
                "--json"
            },
            new CliRuntimeOptions
            {
                LocalLanIpsOverride = new[] { "10.0.50.10" }
            }).ConfigureAwait(false);
        AssertEqual(0, statusCode, $"status failed: {statusErr}");
        using (var doc = JsonDocument.Parse(statusOut))
        {
            AssertEqual("Ready", doc.RootElement.GetProperty("tv").GetProperty("readiness").GetProperty("state").GetString(), "status readiness");
            AssertEqual("TESTDUID0001", doc.RootElement.GetProperty("tv").GetProperty("duid").GetString(), "status DUID");
            AssertEqual(heraldServer.CertSha256Hex, doc.RootElement.GetProperty("tv").GetProperty("heraldInfo").GetProperty("certSha256").GetString(), "status TLS pin");
        }

        // 2. cert login --manual-callback
        const string fakeOAuthToken = "CLI_TRANSIENT_TOKEN_98765";
        string callbackUrl = $"http://localhost:4794/signin/callback?access_token={fakeOAuthToken}&userId=uid_cli_1&inputEmailID=user%40example.com";
        var (loginCode, loginOut, loginErr) = await RunCliAsync(
            new[]
            {
                "cert", "login",
                "--tv", "127.0.0.1",
                "--sdb-port", sdbd.Port.ToString(),
                "--data-dir", dataDir,
                "--profile", "default",
                "--author-name", "HeraldTest",
                "--manual-callback", callbackUrl,
                "--json"
            },
            new CliRuntimeOptions
            {
                CertEndpoints = certServer.CreateEndpoints()
            }).ConfigureAwait(false);
        AssertEqual(0, loginCode, $"cert login failed: {loginErr}");
        AssertTrue(!loginOut.Contains(fakeOAuthToken, StringComparison.Ordinal), "cert login output must never echo OAuth token");

        // Verify zero token persistence anywhere under dataDir.
        foreach (string file in Directory.EnumerateFiles(dataDir, "*", SearchOption.AllDirectories))
        {
            byte[] raw = File.ReadAllBytes(file);
            string text = Encoding.UTF8.GetString(raw);
            AssertTrue(!text.Contains(fakeOAuthToken, StringComparison.Ordinal), $"OAuth token leaked into {file}");
        }

        // 3. cert status --json
        var (certStCode, certStOut, certStErr) = await RunCliAsync(
            new[] { "cert", "status", "--data-dir", dataDir, "--profile", "default", "--tv-duid", "TESTDUID0001", "--json" },
            new CliRuntimeOptions()).ConfigureAwait(false);
        AssertEqual(0, certStCode, $"cert status failed: {certStErr}");
        using (var doc = JsonDocument.Parse(certStOut))
        {
            AssertEqual("Valid", doc.RootElement.GetProperty("status").GetString(), "cert status should be Valid");
        }

        // 4. cert export + cert import into fresh data dir
        string backupZip = Path.Combine(env.Dir, "backup.zip");
        var (expCode, _, expErr) = await RunCliAsync(
            new[] { "cert", "export", "--data-dir", dataDir, "--profile", "default", "--out", backupZip },
            new CliRuntimeOptions()).ConfigureAwait(false);
        AssertEqual(0, expCode, $"cert export failed: {expErr}");
        AssertTrue(File.Exists(backupZip), "backup.zip should exist");

        string restoredDir = Path.Combine(env.Dir, "restored");
        var (impCode, _, impErr) = await RunCliAsync(
            new[] { "cert", "import", "--data-dir", restoredDir, "--file", backupZip },
            new CliRuntimeOptions()).ConfigureAwait(false);
        AssertEqual(0, impCode, $"cert import failed: {impErr}");

        // 5. sign <unsigned.tpk> -o <signed.tpk> --duid TESTDUID0001
        string signedTpk = Path.Combine(env.Dir, "HeraldReceiver-signed.tpk");
        var (signCode, _, signErr) = await RunCliAsync(
            new[] { "sign", unsignedTpk, "-o", signedTpk, "--data-dir", restoredDir, "--profile", "default", "--duid", "TESTDUID0001", "--json" },
            new CliRuntimeOptions()).ConfigureAwait(false);
        AssertEqual(0, signCode, $"sign failed: {signErr}");
        TizenSignatureVerificationResult verify = TizenSignatureVerifier.VerifyPackage(signedTpk, expectedDuid: "TESTDUID0001");
        AssertTrue(verify.IsValid && verify.CoversExpectedDuid, "signed TPK should pass independent verifier");

        // 6. launch + uninstall
        var (launchCode, launchOut, launchErr) = await RunCliAsync(
            new[] { "launch", "--tv", "127.0.0.1", "--sdb-port", sdbd.Port.ToString(), "--json" },
            new CliRuntimeOptions()).ConfigureAwait(false);
        AssertEqual(0, launchCode, $"launch failed: {launchErr}");
        AssertTrue(launchOut.Contains("4242", StringComparison.Ordinal), "launch should report PID 4242");

        var (uninstCode, _, uninstErr) = await RunCliAsync(
            new[] { "uninstall", "--tv", "127.0.0.1", "--sdb-port", sdbd.Port.ToString(), "--json" },
            new CliRuntimeOptions()).ConfigureAwait(false);
        AssertEqual(0, uninstCode, $"uninstall failed: {uninstErr}");
    }

    private static async Task TestCliInstallFlowsAsync()
    {
        using var env = new TempTestDir();
        await using var sdbd = new MockSdbdServer();
        await using var certServer = new MockSamsungCertServer();
        await using var heraldServer = new MockHeraldHttpsServer("0.5.0");

        string dataDir = Path.Combine(env.Dir, "data");
        string unsignedTpk = CreateSyntheticHeraldTpk(Path.Combine(env.Dir, "HeraldReceiver-0.5.0-unsigned.tpk"));
        byte[] tpkBytes = File.ReadAllBytes(unsignedTpk);
        await using var releaseServer = new MockGitHubReleaseServer("v0.5.0", "HeraldReceiver-0.5.0-unsigned.tpk", tpkBytes);

        // Provision profile for TESTDUID0001
        await ProvisionProfileAsync(dataDir, "default", "TESTDUID0001", certServer).ConfigureAwait(false);

        // 1. CLI install via Mock GitHub Release (with SHA-256 verification)
        var (rc, stdout, stderr) = await RunCliAsync(
            new[]
            {
                "install", "--tv", "127.0.0.1",
                "--data-dir", dataDir,
                "--sdb-port", sdbd.Port.ToString(),
                "--herald-port", heraldServer.Port.ToString(),
                "--repo", "iwinties/herald",
                "--json"
            },
            new CliRuntimeOptions
            {
                ReleaseApiBaseUrl = releaseServer.BaseUrl,
                AllowLoopbackReleaseHttp = true,
                HeraldProbeTimeout = TimeSpan.FromSeconds(2)
            }).ConfigureAwait(false);
        AssertEqual(0, rc, $"CLI release install failed: {stderr}\n{stdout}");

        using (var doc = JsonDocument.Parse(stdout))
        {
            AssertTrue(doc.RootElement.GetProperty("success").GetBoolean(), "install result should succeed");
            AssertEqual("co.tbrkr.herald", doc.RootElement.GetProperty("packageId").GetString(), "packageId");
            AssertEqual("co.tbrkr.herald.tv", doc.RootElement.GetProperty("appId").GetString(), "appId");
            AssertEqual("v0.5.0", doc.RootElement.GetProperty("releaseTag").GetString(), "releaseTag");
            AssertEqual(4242, doc.RootElement.GetProperty("launchedPid").GetInt32(), "launchedPid");
            AssertEqual(heraldServer.CertSha256Hex, doc.RootElement.GetProperty("heraldInfo").GetProperty("certSha256").GetString(), "heraldInfo TLS pin");
        }

        // Verify pushed TPK in MockSdbdServer is validly signed for TESTDUID0001 and remote temp was cleaned.
        AssertTrue(sdbd.PushedFiles.Count == 1, $"Expected 1 pushed TPK, got {sdbd.PushedFiles.Count}");
        byte[] pushedBytes = sdbd.PushedFiles.Values.First();
        using (var ms = new MemoryStream(pushedBytes))
        {
            TizenSignatureVerificationResult check = TizenSignatureVerifier.VerifyPackage(ms, expectedDuid: "TESTDUID0001");
            AssertTrue(check.IsValid && check.CoversExpectedDuid, "Pushed TPK on TV must pass independent XMLDSIG verification");
        }
        AssertTrue(sdbd.RemovedFiles.Count >= 1, "Remote temp TPK must be cleaned up via SDB");

        // 2. CLI install via local --tpk
        var (rc2, stdout2, stderr2) = await RunCliAsync(
            new[]
            {
                "install", "--tv", "127.0.0.1",
                "--tpk", unsignedTpk,
                "--data-dir", dataDir,
                "--sdb-port", sdbd.Port.ToString(),
                "--herald-port", heraldServer.Port.ToString(),
                "--no-launch",
                "--json"
            },
            new CliRuntimeOptions
            {
                HeraldProbeTimeout = TimeSpan.FromSeconds(1)
            }).ConfigureAwait(false);
        AssertEqual(0, rc2, $"CLI local --tpk install failed: {stderr2}\n{stdout2}");
    }

    private static async Task TestWorkflowBlockersAndRetryAsync()
    {
        using var env = new TempTestDir();
        await using var sdbd = new MockSdbdServer();
        await using var certServer = new MockSamsungCertServer();
        string dataDir = Path.Combine(env.Dir, "data");
        string unsignedTpk = CreateSyntheticHeraldTpk(Path.Combine(env.Dir, "HeraldReceiver-0.5.0-unsigned.tpk"));

        var store = new CertificateProfileStore(dataDir);
        var workflow = new InstallerWorkflow(store);

        // 1. Missing certificate -> NeedsCertificate
        InstallResult noCert = await workflow.RunInstallAsync(new InstallOptions
        {
            TvIp = "127.0.0.1",
            LocalTpkPath = unsignedTpk,
            SdbPort = sdbd.Port,
            HeraldProbeTimeout = TimeSpan.Zero
        }).ConfigureAwait(false);
        AssertTrue(!noCert.Success, "Missing cert should fail");
        AssertEqual(InstallerWorkflow.BlockerNeedsCertificate, noCert.Blocker, "BlockerNeedsCertificate");

        // 2. Missing DUID -> NeedsDuidExpansion
        await ProvisionProfileAsync(dataDir, "default", "OTHERDUID999", certServer).ConfigureAwait(false);
        InstallResult wrongDuid = await workflow.RunInstallAsync(new InstallOptions
        {
            TvIp = "127.0.0.1",
            LocalTpkPath = unsignedTpk,
            SdbPort = sdbd.Port,
            HeraldProbeTimeout = TimeSpan.Zero
        }).ConfigureAwait(false);
        AssertTrue(!wrongDuid.Success, "Missing DUID should fail");
        AssertEqual(InstallerWorkflow.BlockerNeedsDuidExpansion, wrongDuid.Blocker, "BlockerNeedsDuidExpansion");

        // 3. Expand profile with TESTDUID0001, then simulate TV too old (8.0 vs 9.0) -> TvTooOld before push
        await ProvisionProfileAsync(dataDir, "default", "TESTDUID0001", certServer).ConfigureAwait(false);
        sdbd.Capabilities["platform_version"] = "8.0";
        InstallResult tooOld = await workflow.RunInstallAsync(new InstallOptions
        {
            TvIp = "127.0.0.1",
            LocalTpkPath = unsignedTpk,
            SdbPort = sdbd.Port,
            HeraldProbeTimeout = TimeSpan.Zero
        }).ConfigureAwait(false);
        AssertTrue(!tooOld.Success, "Tizen 8.0 TV must fail fast for api-version 9.0 TPK");
        AssertEqual(InstallerWorkflow.BlockerTvTooOld, tooOld.Blocker, "BlockerTvTooOld");
        AssertEqual(0, sdbd.PushedFiles.Count, "No file should be pushed when TV Tizen OS is too old");

        // 4. Author cert mismatch ([118, -22]): fail closed by default, succeed with ReinstallOnAuthorMismatch
        sdbd.Capabilities["platform_version"] = "9.0";
        int installCalls = 0;
        bool uninstalled = false;
        sdbd.CustomShellHandler = cmd =>
        {
            if (cmd.StartsWith("0 vd_appinstall ", StringComparison.Ordinal))
            {
                installCalls++;
                return uninstalled
                    ? "install completed\n"
                    : "processing result : Author certificate not match [118, -22] failed\n";
            }
            if (cmd.StartsWith("0 vd_appuninstall ", StringComparison.Ordinal))
            {
                uninstalled = true;
                return "uninstall completed\n";
            }
            return string.Empty;
        };

        InstallResult failMismatch = await workflow.RunInstallAsync(new InstallOptions
        {
            TvIp = "127.0.0.1",
            LocalTpkPath = unsignedTpk,
            SdbPort = sdbd.Port,
            NoLaunch = true,
            ReinstallOnAuthorMismatch = false,
            HeraldProbeTimeout = TimeSpan.Zero
        }).ConfigureAwait(false);
        AssertTrue(!failMismatch.Success, "Author mismatch without opt-in flag must fail closed");
        AssertEqual(InstallerWorkflow.BlockerAuthorCertMismatch, failMismatch.Blocker, "BlockerAuthorCertMismatch");
        AssertTrue(!uninstalled, "Uninstall must NOT run when ReinstallOnAuthorMismatch is false");

        InstallResult retryOk = await workflow.RunInstallAsync(new InstallOptions
        {
            TvIp = "127.0.0.1",
            LocalTpkPath = unsignedTpk,
            SdbPort = sdbd.Port,
            NoLaunch = true,
            ReinstallOnAuthorMismatch = true,
            HeraldProbeTimeout = TimeSpan.Zero
        }).ConfigureAwait(false);
        AssertTrue(retryOk.Success, $"Author mismatch with opt-in flag should uninstall & retry: {retryOk.Error}");
        AssertTrue(retryOk.ReinstalledAfterAuthorMismatch, "Should record ReinstalledAfterAuthorMismatch=true");
        AssertTrue(uninstalled && installCalls >= 3, "Should have uninstalled and retried install");
    }

    private static async Task TestWebWizardEmbeddedAssetsAsync()
    {
        using var env = new TempTestDir();
        await using var server = new WebWizardServer(new WebWizardOptions
        {
            BindAddress = "127.0.0.1",
            Port = 0,
            DataDir = Path.Combine(env.Dir, "data"),
            IngressMode = false
        });
        server.Start();

        using var http = new HttpClient();
        string html = await http.GetStringAsync($"{server.BaseUrl}/").ConfigureAwait(false);
        string js = await http.GetStringAsync($"{server.BaseUrl}/app.js").ConfigureAwait(false);
        string css = await http.GetStringAsync($"{server.BaseUrl}/style.css").ConfigureAwait(false);

        AssertTrue(html.Contains("./style.css", StringComparison.Ordinal), "HTML must load relative ./style.css");
        AssertTrue(html.Contains("./app.js", StringComparison.Ordinal), "HTML must load relative ./app.js");
        AssertTrue(!html.Contains("https://", StringComparison.OrdinalIgnoreCase), "HTML must have zero external CDNs");
        AssertTrue(!css.Contains("https://", StringComparison.OrdinalIgnoreCase), "CSS must have zero external CDNs");
        AssertTrue(js.Contains("./api/info", StringComparison.Ordinal), "JS must use relative ./api/info");
        AssertTrue(js.Contains("./api/install", StringComparison.Ordinal), "JS must use relative ./api/install");
        AssertTrue(!js.Contains("\"/api/", StringComparison.Ordinal) && !js.Contains("'/api/", StringComparison.Ordinal) && !js.Contains("`/api/", StringComparison.Ordinal),
            "JS must never use leading-slash /api/ URLs (breaks HA Ingress)");
        AssertTrue(js.Contains("X-Herald-Wizard", StringComparison.Ordinal), "JS must attach X-Herald-Wizard CSRF header");

        const string expectedWarning =
            "Removing Herald can erase this TV's original Free limits, settings and pairings. " +
            "Update in place with your original Author certificate profile to keep them.";

        Match mismatchInput = Regex.Match(html, @"<input\b[^>]*\bid=""reinstallMismatch""[^>]*>", RegexOptions.None);
        AssertTrue(mismatchInput.Success, "HTML must include #reinstallMismatch checkbox");
        AssertTrue(!Regex.IsMatch(mismatchInput.Value, @"\bchecked\b", RegexOptions.IgnoreCase),
            "#reinstallMismatch must stay unchecked by default");
        AssertTrue(mismatchInput.Value.Contains("aria-describedby=\"reinstallMismatchWarning\"", StringComparison.Ordinal),
            "#reinstallMismatch must reference #reinstallMismatchWarning");

        int mismatchPos = html.IndexOf("id=\"reinstallMismatch\"", StringComparison.Ordinal);
        int warningPos = html.IndexOf("id=\"reinstallMismatchWarning\"", StringComparison.Ordinal);
        AssertTrue(warningPos > mismatchPos && warningPos - mismatchPos < 320,
            "#reinstallMismatchWarning must appear directly beside #reinstallMismatch");
        AssertTrue(html.Contains(expectedWarning, StringComparison.Ordinal),
            "HTML must include the plain removal and in-place update warning");

        int panelPos = html.IndexOf("id=\"uninstallConfirmPanel\"", StringComparison.Ordinal);
        int cancelPos = html.IndexOf("id=\"uninstallCancelBtn\"", StringComparison.Ordinal);
        int confirmPos = html.IndexOf("id=\"uninstallConfirmBtn\"", StringComparison.Ordinal);
        AssertTrue(panelPos > 0 && cancelPos > panelPos && confirmPos > cancelPos,
            "Uninstall confirmation panel must place Cancel before Remove Herald");
        AssertTrue(html.Contains("id=\"uninstallConfirmPanel\" class=\"callout warn hidden\" role=\"alertdialog\"", StringComparison.Ordinal),
            "Uninstall confirmation panel must start hidden with role=alertdialog");
        AssertTrue(html.Contains("id=\"uninstallCancelBtn\" class=\"btn btn-primary\"", StringComparison.Ordinal),
            "Cancel must be styled as the safe primary choice");
        AssertTrue(js.Contains("async function onUninstall()", StringComparison.Ordinal),
            "JS must keep onUninstall handler");
        AssertTrue(js.Contains("cancelBtn.focus()", StringComparison.Ordinal),
            "Uninstall confirmation must focus Cancel by default");
        AssertTrue(html[panelPos..cancelPos].Contains(expectedWarning, StringComparison.Ordinal),
            "The confirmation must contain the same warning as the reinstall option");
        int onUninstallStart = js.IndexOf("async function onUninstall()", StringComparison.Ordinal);
        int confirmUninstallStart = js.IndexOf("async function confirmUninstall()", StringComparison.Ordinal);
        AssertTrue(onUninstallStart > 0 && confirmUninstallStart > onUninstallStart,
            "JS must define onUninstall before confirmUninstall");
        AssertTrue(!js[onUninstallStart..confirmUninstallStart].Contains("confirm(", StringComparison.Ordinal),
            "onUninstall must use the in-page safe-default confirmation panel without calling window.confirm");
    }

    private static async Task TestWebWizardSecurityGuardsAsync()
    {
        using var env = new TempTestDir();

        // 1. Standalone server rejects POST without X-Herald-Wizard: 1
        await using (var standalone = new WebWizardServer(new WebWizardOptions
        {
            BindAddress = "127.0.0.1",
            Port = 0,
            DataDir = Path.Combine(env.Dir, "data1"),
            IngressMode = false
        }))
        {
            standalone.Start();
            using var http = new HttpClient();

            using var noCsrfResp = await http.PostAsync(
                $"{standalone.BaseUrl}/api/oauth/start",
                new StringContent("{}", Encoding.UTF8, "application/json")).ConfigureAwait(false);
            AssertEqual(HttpStatusCode.Forbidden, noCsrfResp.StatusCode, "POST without X-Herald-Wizard must return 403");

            using var wrongCsrfReq = new HttpRequestMessage(HttpMethod.Post, $"{standalone.BaseUrl}/api/oauth/start")
            {
                Content = new StringContent("{}", Encoding.UTF8, "application/json")
            };
            wrongCsrfReq.Headers.Add(WebWizardServer.WizardCsrfHeader, "0");
            using var wrongCsrfResp = await http.SendAsync(wrongCsrfReq).ConfigureAwait(false);
            AssertEqual(HttpStatusCode.Forbidden, wrongCsrfResp.StatusCode, "POST with wrong X-Herald-Wizard must return 403");
        }

        // 2. Ingress mode rejects requests from non-allowlisted remote IPs (simulate by allowing only 172.30.32.2 while calling from 127.0.0.1)
        await using (var ingressBlocked = new WebWizardServer(new WebWizardOptions
        {
            BindAddress = "127.0.0.1",
            Port = 0,
            DataDir = Path.Combine(env.Dir, "data2"),
            IngressMode = true,
            IngressAllowedRemoteIps = new[] { "172.30.32.2" }
        }))
        {
            ingressBlocked.Start();
            using var http = new HttpClient();
            using var respInfo = await http.GetAsync($"{ingressBlocked.BaseUrl}/api/info").ConfigureAwait(false);
            AssertEqual(HttpStatusCode.Forbidden, respInfo.StatusCode, "Ingress mode must return 403 for non-proxy client IP");
            using var respRoot = await http.GetAsync($"{ingressBlocked.BaseUrl}/").ConfigureAwait(false);
            AssertEqual(HttpStatusCode.Forbidden, respRoot.StatusCode, "Ingress mode must return 403 on / for non-proxy client IP");
        }

        // A custom Supervisor network: one address replaces the default proxy, and anything else is a mistake to report.
        Environment.SetEnvironmentVariable("HERALD_TIZEN_INGRESS_IP", "not an address");
        try
        {
            var custom = new WebWizardOptions { Port = 0, DataDir = Path.Combine(env.Dir, "data-ip"), IngressMode = true };
            bool refused = false;
            try { await using var bad = new WebWizardServer(custom); }
            catch (ArgumentException) { refused = true; }
            AssertTrue(refused, "A wrong supervisor_ip stops the start");
            Environment.SetEnvironmentVariable("HERALD_TIZEN_INGRESS_IP", "172.40.32.2");
            await using var good = new WebWizardServer(custom);
        }
        finally
        {
            Environment.SetEnvironmentVariable("HERALD_TIZEN_INGRESS_IP", null);
        }

        // 3. Ingress mode allows allowlisted client IP and reports mode == "ha_ingress"
        await using (var ingressAllowed = new WebWizardServer(new WebWizardOptions
        {
            BindAddress = "127.0.0.1",
            Port = 0,
            DataDir = Path.Combine(env.Dir, "data3"),
            IngressMode = true,
            IngressAllowedRemoteIps = new[] { "172.30.32.2", "127.0.0.1" }
        }))
        {
            ingressAllowed.Start();
            using var http = new HttpClient();
            string infoJson = await http.GetStringAsync($"{ingressAllowed.BaseUrl}/api/info").ConfigureAwait(false);
            using var doc = JsonDocument.Parse(infoJson);
            AssertEqual("ha_ingress", doc.RootElement.GetProperty("mode").GetString(), "Ingress mode string");
            AssertTrue(doc.RootElement.GetProperty("ingressMode").GetBoolean(), "ingressMode=true");
            AssertTrue(!doc.RootElement.GetProperty("loopbackOAuthSupported").GetBoolean(), "loopbackOAuthSupported=false in Ingress");
        }
    }

    private static async Task TestUpdateWaitsWhileBusyAsync(WebWizardOptions options, MockSdbdServer sdb,
        MockHeraldHttpsServer receiver, DateTimeOffset start)
    {
        string file = Path.Combine(options.DataDir!, "automatic-updates.json");
        string before = File.ReadAllText(file);
        // The file as an installer without WaitingSince wrote it, and an installed version older than the release.
        File.WriteAllText(file, Regex.Replace(before, ",\"WaitingSince\":[^,}]*", "")
            .Replace("\"Version\":\"0.5.0\"", "\"Version\":\"0.4.12\"").Replace("\"Status\":\"current\"", "\"Status\":\"scheduled\""));
        string enrolled = File.ReadAllText(file);
        AssertTrue(!enrolled.Contains("WaitingSince") && enrolled.Contains("0.4.12"), "Old saved format");
        await using var server = new WebWizardServer(options);
        bool Installed() => sdb.PushedFiles.Keys.Any(key => key.EndsWith(".tpk", StringComparison.Ordinal));
        async Task<JsonElement> Run(DateTimeOffset at, params bool?[] answers)
        {
            receiver.Busy.Clear();
            foreach (var answer in answers) receiver.Busy.Enqueue(answer);
            await server.Updates.RunDueAsync(at, default).ConfigureAwait(false);
            return JsonDocument.Parse(File.ReadAllText(file)).RootElement[0];
        }

        start = start.AddDays(1);
        var row = await Run(start, true).ConfigureAwait(false);
        AssertEqual("waiting", row.GetProperty("Status").GetString(), "A card on the TV holds the update");
        AssertEqual(start.AddMinutes(10).ToUnixTimeMilliseconds(), row.GetProperty("NextCheck").GetInt64(), "Look again in 10 minutes");
        row = await Run(start.AddMinutes(10), false, true).ConfigureAwait(false);
        AssertEqual("waiting", row.GetProperty("Status").GetString(), "A card that opens during the download still counts");
        AssertEqual(start.ToUnixTimeMilliseconds(), row.GetProperty("WaitingSince").GetInt64(), "24 hours from the first wait");
        AssertTrue(!Installed(), "Nothing uploaded while busy");
        row = await Run(start.AddHours(24), true).ConfigureAwait(false);
        AssertEqual("updated", row.GetProperty("Status").GetString(), "A page that never closes can't hold an update");
        AssertTrue(Installed() && row.GetProperty("WaitingSince").ValueKind == JsonValueKind.Null, "Installed once, wait forgotten");

        sdb.PushedFiles.Clear();
        File.WriteAllText(file, enrolled);
        await Run(start.AddDays(3), (bool?)null).ConfigureAwait(false);
        AssertTrue(Installed(), "An older receiver without busy updates as before");
        sdb.PushedFiles.Clear();
        File.WriteAllText(file, before);
        receiver.Busy.Clear();
    }

    private static async Task TestAutomaticUpdatesAsync()
    {
        using var temp = new TempTestDir();
        using var http = new HttpClient();
        await using var sdb = new MockSdbdServer();
        await using var cert = new MockSamsungCertServer();
        await using var rest = new MockTvRestServer("TEST", developerMode: "1", developerIp: "127.0.0.1");
        await using var receiver = new MockHeraldHttpsServer("0.4.12");
        var data = Path.Combine(temp.Dir, "data");
        await ProvisionProfileAsync(data, "default", "TESTDUID0001", cert).ConfigureAwait(false);
        var bytes = File.ReadAllBytes(CreateSyntheticHeraldTpk(Path.Combine(temp.Dir, "candidate.tpk")));
        await using var release = new MockGitHubReleaseServer("v0.11.0-beta.1", "HeraldReceiver-0.5.0-unsigned.tpk", bytes);
        var options = new WebWizardOptions {
            Port = 0, DataDir = data, DefaultRestPort = rest.Port, DefaultSdbPort = sdb.Port,
            DefaultHeraldPort = receiver.Port, ReleaseApiBaseUrl = release.BaseUrl, AllowLoopbackReleaseHttp = true
        };
        const string tv = "127.0.0.1";
        DateTimeOffset now = DateTimeOffset.UtcNow.AddMinutes(2);
        await using (var initial = new WebWizardServer(options))
        {
            initial.Start();
            string endpoint = initial.BaseUrl + "/api/auto-updates";
            AssertEqual(0, initial.Updates.List().Length, "No enrollment without a verified installation");
            var found = await TvDiscovery.ProbeHostAsync(tv, rest.Port, receiver.Port, sdb.Port);
            int searches = 0;
            Task<IReadOnlyList<DiscoveredTv>> Discover(CancellationToken _)
            {
                searches++;
                return Task.FromResult<IReadOnlyList<DiscoveredTv>>([found]);
            }
            sdb.Capabilities["duid"] = "DIFFERENTTV";
            await initial.Updates.DiscoverExistingAsync(now, default, Discover);
            AssertEqual(0, initial.Updates.List().Length, "Do not enroll unknown TVs");
            sdb.Capabilities["duid"] = "TESTDUID0001";
            await initial.Updates.DiscoverExistingAsync(now.AddMinutes(5), default, Discover);
            AssertEqual(1, searches, "No discovery storm");
            await initial.Updates.DiscoverExistingAsync(now.AddHours(1), default, Discover);
            AssertEqual(1, initial.Updates.List().Length, "Previously installed Herald picked up without UI enrollment");
            AssertTrue(sdb.PushedFiles.IsEmpty, "Matching alone does not install any package");
            initial.Updates.Remove(tv);
            await using (var restart = new WebWizardServer(options))
            {
                await restart.Updates.DiscoverExistingAsync(now.AddDays(2), default, Discover);
                AssertEqual(0, restart.Updates.List().Length, "Turn off survives restart");
                AssertEqual(1, restart.Updates.DisabledTvs().Length, "Opt-out retained");
                AssertEqual(2, searches, "No discovery when all saved TVs are accounted for");
                AssertEqual("off", restart.Updates.AfterInstall(new InstallOptions
                {
                    TvIp = "192.0.2.82", SdbPort = sdb.Port, RestPort = rest.Port, HeraldPort = receiver.Port
                }, new InstallResult
                {
                    Success = true, Duid = "TESTDUID0001", HeraldInfo = found.HeraldInfo,
                    TvPlatformVersion = "9.0", PackageId = CliCommandRouter.DefaultPackageId,
                    AppId = CliCommandRouter.DefaultAppId, PackageVersion = "0.4.12"
                }, true), "Changing IP does not discard an opt-out for the same TV");
            }
            using var forbidden = await http.PostAsync(endpoint, null).ConfigureAwait(false);
            AssertEqual(HttpStatusCode.Forbidden, forbidden.StatusCode, "Enrollment needs the wizard header");
            using var bad = await PostWizardJsonAsync(http, endpoint, new { tv, enabled = true, profile = "missing" }, HttpStatusCode.Conflict);
            using var enrolled = await PostWizardJsonAsync(http, endpoint, new { tv, enabled = true });
            AssertEqual(1, enrolled.RootElement.GetProperty("updates").GetArrayLength(), "Enroll an installed receiver");
            // The router gives the TV another address. The same TV keeps its updates there.
            const string moved = "192.0.2.82";
            string Address() => JsonSerializer.SerializeToElement(initial.Updates.List()[0]).GetProperty("Tv").GetString()!;
            string Installed(string address, HeraldReceiverInfo? info) => initial.Updates.AfterInstall(
                new InstallOptions { TvIp = address, SdbPort = sdb.Port, RestPort = rest.Port, HeraldPort = receiver.Port },
                new InstallResult
                {
                    Success = true, Duid = "TESTDUID0001", HeraldInfo = info, TvPlatformVersion = "9.0",
                    PackageId = CliCommandRouter.DefaultPackageId, AppId = CliCommandRouter.DefaultAppId, PackageVersion = "0.4.12"
                }, true);
            AssertEqual("attention", Installed(moved, found.HeraldInfo! with { CertSha256 = new string('a', 64) }), "Another receiver certificate");
            AssertEqual(tv, Address(), "keeps the old address");
            AssertEqual("enabled", Installed(moved, found.HeraldInfo), "Updates move along with the TV");
            AssertEqual(1, initial.Updates.List().Length, "as one entry");
            AssertEqual(moved, Address(), "at the new address");
            string schedule = Path.Combine(data, "automatic-updates.json");
            await initial.Updates.DiscoverExistingAsync(now.AddHours(3), default, Discover);
            AssertEqual(moved, Address(), "A TV that answers is not looked for");
            File.WriteAllText(schedule, File.ReadAllText(schedule).Replace("\"scheduled\"", "\"retry\"", StringComparison.Ordinal));
            await initial.Updates.DiscoverExistingAsync(now.AddHours(5), default, Discover);
            AssertEqual(tv, Address(), "The hourly search finds an unreachable TV at its new address");
            // The TV that had that address before was opted out. Its entry says nothing about this one.
            AssertEqual("enabled", Installed(moved, found.HeraldInfo), "Back to the first address");
            var rows = JsonNode.Parse(File.ReadAllText(schedule))!.AsArray();
            rows[0]!["Status"] = "retry";
            var other = rows[0]!.DeepClone();
            (other["Tv"], other["Duid"], other["Status"], other["Consent"], other["Version"]) =
                (tv, "ANOTHERTV", "disabled", Guid.Empty.ToString(), "");
            rows.Add(other);
            File.WriteAllText(schedule, rows.ToJsonString());
            await initial.Updates.DiscoverExistingAsync(now.AddHours(7), default, Discover);
            AssertEqual(tv, Address(), "An opted-out TV's old address is free for another TV");
            AssertTrue(!enrolled.RootElement.GetRawText().Contains("TESTDUID") &&
                !enrolled.RootElement.GetRawText().Contains(receiver.CertSha256Hex), "Private identity must stay off the wire");
        }
        await using var server = new WebWizardServer(options);
        server.Start();
        string url = server.BaseUrl + "/api/auto-updates";
        async Task<string> Status()
        {
            using var doc = JsonDocument.Parse(await http.GetStringAsync(url));
            return doc.RootElement.GetProperty("updates")[0].GetProperty("status").GetString()!;
        }
        AssertEqual("scheduled", await Status(), "Enrollment survives restart");
        sdb.Capabilities["duid"] = "CHANGEDTV001";
        await server.Updates.RunDueAsync(now, default);
        AssertEqual("attention", await Status(), "A changed device must be blocked");
        AssertTrue(sdb.PushedFiles.IsEmpty, "Changed TV receives no files");
        sdb.Capabilities["duid"] = "TESTDUID0001";
        await server.Updates.RunDueAsync(now.AddHours(3), default);
        AssertTrue(sdb.PushedFiles.IsEmpty, "Wait until the next check");
        await server.Updates.RunDueAsync(now.AddDays(1), default);
        AssertEqual("updated", await Status(), "A published prerelease with a newer TV package installs");
        AssertTrue(sdb.PushedFiles.Keys.Any(key => key.EndsWith(".tpk", StringComparison.Ordinal)), "TPK uploaded");
        sdb.PushedFiles.Clear();
        await server.Updates.RunDueAsync(now.AddDays(2), default);
        AssertEqual("current", await Status(), "Previous installed version prevents repeated installs on stale reports");
        AssertTrue(sdb.PushedFiles.IsEmpty, "Equal version skipped");
        await TestUpdateWaitsWhileBusyAsync(options, sdb, receiver, now.AddDays(2.5)).ConfigureAwait(false);
        await using var missing = new MockHeraldHttpsServer("0.1.0");
        await using (var other = new WebWizardServer(options with { DefaultHeraldPort = missing.Port }))
        {
            await other.Updates.RunDueAsync(now.AddDays(3), default);
            AssertEqual("attention", await Status(), "A changed receiver certificate blocks the update");
            AssertTrue(sdb.PushedFiles.IsEmpty, "No upload to a different receiver");
        }
        using var removed = await PostWizardJsonAsync(http, url, new { tv, enabled = false });
        AssertEqual(0, removed.RootElement.GetProperty("updates").GetArrayLength(), "Turn off");
        await server.Updates.RunDueAsync(now.AddDays(4), default);
        AssertTrue(sdb.PushedFiles.IsEmpty, "Disabled TV skipped");

        // The advertised receiver version has to agree with the verified archive.
        await using var mislabeled = new MockGitHubReleaseServer("v0.12.0", "HeraldReceiver-0.6.0-unsigned.tpk", bytes);
        await using var mismatch = new WebWizardServer(options with { ReleaseApiBaseUrl = mislabeled.BaseUrl });
        await mismatch.Updates.ConfigureAsync(tv, "default", true, default);
        await mismatch.Updates.RunDueAsync(now, default);
        AssertEqual("attention", await Status(), "Wrong package version rejected");
        AssertTrue(sdb.PushedFiles.IsEmpty, "No payload written on a version mismatch");
        mismatch.Updates.Remove(tv);

        // Tizen 4.0 uses the legacy package and existing device profile.
        sdb.Capabilities["platform_version"] = "4.0";
        var legacyBytes = File.ReadAllBytes(CreateSyntheticHeraldTpk(Path.Combine(temp.Dir, "legacy.tpk"), "4.0"));
        await using var legacyRelease = new MockGitHubReleaseServer("v0.11.0", "HeraldReceiver-0.5.0-tizen40-unsigned.tpk", legacyBytes);
        await using var legacy = new WebWizardServer(options with { ReleaseApiBaseUrl = legacyRelease.BaseUrl });
        await legacy.Updates.ConfigureAsync(tv, "default", true, default);
        await legacy.Updates.RunDueAsync(now, default);
        AssertEqual("updated", await Status(), "Tizen 4.0 receives its compatible TPK");
        AssertTrue(sdb.PushedFiles.Keys.Any(key => key.EndsWith("/device-profile.xml", StringComparison.Ordinal)), "Legacy TV profile");
        legacy.Updates.Remove(tv);

        var ambiguousData = Path.Combine(temp.Dir, "ambiguous");
        await ProvisionProfileAsync(ambiguousData, "one", "TESTDUID0001", cert);
        await ProvisionProfileAsync(ambiguousData, "two", "TESTDUID0001", cert);
        await using var ambiguous = new WebWizardServer(options with { DataDir = ambiguousData });
        var candidate = await TvDiscovery.ProbeHostAsync(tv, rest.Port, receiver.Port, sdb.Port);
        await ambiguous.Updates.DiscoverExistingAsync(now, default,
            _ => Task.FromResult<IReadOnlyList<DiscoveredTv>>([candidate]));
        AssertEqual(0, ambiguous.Updates.List().Length, "Do not guess when two profiles cover the same TV");
        await ambiguous.Updates.ConfigureAsync(tv, "one", true, default);
        AssertEqual(1, ambiguous.Updates.List().Length, "An explicit profile resolves ambiguity");
    }

    private static async Task TestWebWizardFullFlowAsync()
    {
        using var env = new TempTestDir();
        await using var sdbd = new MockSdbdServer();
        await using var certServer = new MockSamsungCertServer();
        await using var restServer = new MockTvRestServer("QN65WIZARD", developerMode: "1", developerIp: "10.0.50.10");
        await using var heraldServer = new MockHeraldHttpsServer("0.5.0");

        string unsignedTpk = CreateSyntheticHeraldTpk(Path.Combine(env.Dir, "HeraldReceiver-0.5.0-unsigned.tpk"));
        byte[] tpkBytes = File.ReadAllBytes(unsignedTpk);
        await using var releaseServer = new MockGitHubReleaseServer("v0.5.0", "HeraldReceiver-0.5.0-unsigned.tpk", tpkBytes);

        int oauthLoopbackPort = MockSamsungCertServer.AllocateFreePort();
        string dataDir = Path.Combine(env.Dir, "wizard-data");

        await using var server = new WebWizardServer(new WebWizardOptions
        {
            BindAddress = "127.0.0.1",
            Port = 0,
            DataDir = dataDir,
            IngressMode = false,
            CertEndpoints = certServer.CreateEndpoints($"http://localhost:{oauthLoopbackPort}/signin/callback"),
            ReleaseApiBaseUrl = releaseServer.BaseUrl,
            AllowLoopbackReleaseHttp = true,
            OAuthLoopbackPortOverride = oauthLoopbackPort,
            DefaultRestPort = restServer.Port,
            DefaultHeraldPort = heraldServer.Port,
            DefaultSdbPort = sdbd.Port,
            HeraldProbeTimeout = TimeSpan.FromSeconds(2),
            LocalLanIpsOverride = new[] { "10.0.50.10" }
        });
        server.Start();

        using var http = new HttpClient();

        // Step 1: Probe TV
        using (var probeDoc = await PostWizardJsonAsync(http, $"{server.BaseUrl}/api/probe", new { ip = "127.0.0.1", probeSdb = true }).ConfigureAwait(false))
        {
            AssertEqual("Ready", probeDoc.RootElement.GetProperty("tv").GetProperty("readiness").GetProperty("state").GetString(), "Step 1 Ready");
            AssertEqual("TESTDUID0001", probeDoc.RootElement.GetProperty("tv").GetProperty("duid").GetString(), "Step 1 DUID");
        }

        // Step 2: Start loopback OAuth -> simulate browser callback -> verify status never leaks token -> complete provisioning
        const string secretWizardToken = "WIZARD_SECRET_OAUTH_TOKEN_ABC999";
        string fullFlowId;
        using (var startDoc = await PostWizardJsonAsync(http, $"{server.BaseUrl}/api/oauth/start", new { mode = "loopback" }).ConfigureAwait(false))
        {
            AssertTrue(startDoc.RootElement.GetProperty("loopbackListening").GetBoolean(), "Loopback OAuth listener must be active");
            fullFlowId = startDoc.RootElement.GetProperty("flowId").GetString()!;
        }

        using (var cbResp = await http.GetAsync(
            $"http://127.0.0.1:{oauthLoopbackPort}/signin/callback?access_token={secretWizardToken}&userId=uid_wiz&inputEmailID=wiz%40example.com").ConfigureAwait(false))
        {
            AssertEqual(HttpStatusCode.OK, cbResp.StatusCode, "Simulated Samsung callback should return 200 HTML");
        }

        string statusJson = string.Empty;
        for (int i = 0; i < 30; i++)
        {
            statusJson = await http.GetStringAsync($"{server.BaseUrl}/api/oauth/status?flowId={fullFlowId}").ConfigureAwait(false);
            if (statusJson.Contains("\"captured\"", StringComparison.Ordinal))
                break;
            await Task.Delay(50).ConfigureAwait(false);
        }
        AssertTrue(statusJson.Contains("\"captured\"", StringComparison.Ordinal), $"Expected captured OAuth status, got: {statusJson}");
        AssertTrue(!statusJson.Contains(secretWizardToken, StringComparison.Ordinal), "GET /api/oauth/status MUST NOT expose access_token");

        // Re-review regression: status and complete WITHOUT flowId must NOT observe or consume captured login.
        string noFlowStatus = await http.GetStringAsync($"{server.BaseUrl}/api/oauth/status").ConfigureAwait(false);
        AssertTrue(noFlowStatus.Contains("\"hasToken\":false", StringComparison.Ordinal),
            $"GET /api/oauth/status without flowId must not expose captured login, got: {noFlowStatus}");

        using (var noFlowCompleteReq = new HttpRequestMessage(HttpMethod.Post, $"{server.BaseUrl}/api/oauth/complete")
        {
            Content = new StringContent(JsonSerializer.Serialize(new
            {
                profile = "default",
                authorName = "HeraldWizard",
                tvIp = "127.0.0.1",
                useCaptured = true
            }), Encoding.UTF8, "application/json")
        })
        {
            noFlowCompleteReq.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
            using var noFlowResp = await http.SendAsync(noFlowCompleteReq).ConfigureAwait(false);
            AssertEqual(HttpStatusCode.BadRequest, noFlowResp.StatusCode, "POST /api/oauth/complete without flowId must return 400");
        }

        string completeRaw;
        using (var req = new HttpRequestMessage(HttpMethod.Post, $"{server.BaseUrl}/api/oauth/complete")
        {
            Content = new StringContent(JsonSerializer.Serialize(new
            {
                profile = "default",
                authorName = "HeraldWizard",
                tvIp = "127.0.0.1",
                flowId = fullFlowId,
                useCaptured = true
            }), Encoding.UTF8, "application/json")
        })
        {
            req.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
            using var resp = await http.SendAsync(req).ConfigureAwait(false);
            completeRaw = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
            AssertEqual(HttpStatusCode.OK, resp.StatusCode, $"OAuth complete failed: {completeRaw}");
        }
        AssertTrue(!completeRaw.Contains(secretWizardToken, StringComparison.Ordinal), "POST /api/oauth/complete MUST NOT expose access_token");
        AssertTrue(completeRaw.Contains("TESTDUID0001", StringComparison.Ordinal), "Provisioned profile must include TESTDUID0001");

        // Verify /api/certs + POST export (GET must fail 405, missing CSRF must fail 403) + import roundtrip
        string certsJson = await http.GetStringAsync($"{server.BaseUrl}/api/certs?duid=TESTDUID0001").ConfigureAwait(false);
        AssertTrue(certsJson.Contains("\"Valid\"", StringComparison.Ordinal), $"Expected Valid cert status, got {certsJson}");

        using (var getExpResp = await http.GetAsync($"{server.BaseUrl}/api/certs/export?profile=default").ConfigureAwait(false))
        {
            AssertEqual(HttpStatusCode.MethodNotAllowed, getExpResp.StatusCode, "GET /api/certs/export must return 405");
        }

        using (var noCsrfExpResp = await http.PostAsync($"{server.BaseUrl}/api/certs/export?profile=default", null).ConfigureAwait(false))
        {
            AssertEqual(HttpStatusCode.Forbidden, noCsrfExpResp.StatusCode, "POST /api/certs/export without CSRF header must return 403");
        }

        byte[] exportedZip;
        using (var expReq = new HttpRequestMessage(HttpMethod.Post, $"{server.BaseUrl}/api/certs/export?profile=default"))
        {
            expReq.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
            using var expResp = await http.SendAsync(expReq).ConfigureAwait(false);
            AssertEqual(HttpStatusCode.OK, expResp.StatusCode, "POST /api/certs/export with CSRF header should return 200");
            exportedZip = await expResp.Content.ReadAsByteArrayAsync().ConfigureAwait(false);
        }
        AssertTrue(exportedZip.Length > 100, "Exported cert zip should be non-empty");

        using (var impReq = new HttpRequestMessage(HttpMethod.Post, $"{server.BaseUrl}/api/certs/import?overwrite=true")
        {
            Content = new ByteArrayContent(exportedZip)
        })
        {
            impReq.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
            impReq.Content.Headers.ContentType = new MediaTypeHeaderValue("application/octet-stream");
            using var impResp = await http.SendAsync(impReq).ConfigureAwait(false);
            AssertEqual(HttpStatusCode.OK, impResp.StatusCode, "Cert backup import should succeed");
        }

        // Step 3a: Install from GitHub Release JSON -> poll job to completion
        string jobId;
        using (var instDoc = await PostWizardJsonAsync(http, $"{server.BaseUrl}/api/install", new
        {
            tvIp = "127.0.0.1",
            profile = "default",
            repo = "iwinties/herald"
        }, expectedStatus: HttpStatusCode.Accepted).ConfigureAwait(false))
        {
            jobId = instDoc.RootElement.GetProperty("jobId").GetString()!;
        }

        using (var doneSnap = await PollJobUntilDoneAsync(http, server.BaseUrl, jobId).ConfigureAwait(false))
        {
            AssertEqual("done", doneSnap.RootElement.GetProperty("status").GetString(), "Release install job should complete with done");
            AssertEqual(heraldServer.CertSha256Hex,
                doneSnap.RootElement.GetProperty("result").GetProperty("heraldInfo").GetProperty("certSha256").GetString(),
                "Step 4 pairing fingerprint must match mock Herald TLS cert");
        }

        AssertEqual(1, server.Updates.List().Length, "Default-on after verified official install");
        async Task<string> InstallWithPreference(bool autoUpdates)
        {
            using var start = await PostWizardJsonAsync(http, $"{server.BaseUrl}/api/install", new
            {
                tvIp = "127.0.0.1", profile = "default", autoUpdates
            }, HttpStatusCode.Accepted);
            using var done = await PollJobUntilDoneAsync(http, server.BaseUrl, start.RootElement.GetProperty("jobId").GetString()!);
            return done.RootElement.GetProperty("result").GetProperty("updateStatus").GetString()!;
        }
        AssertEqual("off", await InstallWithPreference(false), "Unchecked box keeps manual updates");
        AssertEqual("off", await InstallWithPreference(true), "New default does not override saved choice");
        await server.Updates.ConfigureAsync("127.0.0.1", "default", true, default);
        AssertEqual(1, server.Updates.List().Length, "Explicit re-enable");

        // Step 3b: Install via raw binary .tpk upload
        string uploadJobId;
        using (var upReq = new HttpRequestMessage(HttpMethod.Post, $"{server.BaseUrl}/api/install?tvIp=127.0.0.1&profile=default&noLaunch=true")
        {
            Content = new ByteArrayContent(tpkBytes)
        })
        {
            upReq.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
            upReq.Content.Headers.ContentType = new MediaTypeHeaderValue("application/octet-stream");
            using var upResp = await http.SendAsync(upReq).ConfigureAwait(false);
            string body = await upResp.Content.ReadAsStringAsync().ConfigureAwait(false);
            AssertEqual(HttpStatusCode.Accepted, upResp.StatusCode, $"Binary TPK upload install failed: {body}");
            using var upDoc = JsonDocument.Parse(body);
            uploadJobId = upDoc.RootElement.GetProperty("jobId").GetString()!;
        }

        using (var upDone = await PollJobUntilDoneAsync(http, server.BaseUrl, uploadJobId).ConfigureAwait(false))
        {
            AssertEqual("done", upDone.RootElement.GetProperty("status").GetString(), "Uploaded TPK install job should complete with done");
        }

        AssertEqual(0, server.Updates.List().Length, "Never auto-replace a local package");
        AssertEqual(1, server.Updates.DisabledTvs().Length, "Manual upload suspends automatic updates");
        // Step 4: Launch & Uninstall endpoints
        using (var launchDoc = await PostWizardJsonAsync(http, $"{server.BaseUrl}/api/tv/launch", new { tvIp = "127.0.0.1" }).ConfigureAwait(false))
        {
            AssertEqual(4242, launchDoc.RootElement.GetProperty("pid").GetInt32(), "Launch endpoint PID");
        }

        using (var uninstDoc = await PostWizardJsonAsync(http, $"{server.BaseUrl}/api/tv/uninstall", new { tvIp = "127.0.0.1" }).ConfigureAwait(false))
        {
            AssertTrue(uninstDoc.RootElement.GetProperty("result").GetProperty("success").GetBoolean(), "Uninstall endpoint success");
        }
    }

    private static Task TestHaAddonArtifactsAsync()
    {
        string repoRoot = FindRepoRoot();
        string haAddonDir = Path.Combine(repoRoot, "tizen", "installer", "ha-addon");
        string addonDir = Path.Combine(haAddonDir, "herald_tizen_installer");

        string[] requiredFiles =
        {
            Path.Combine(haAddonDir, "repository.yaml"),
            Path.Combine(addonDir, "config.yaml"),
            Path.Combine(addonDir, "build.yaml"),
            Path.Combine(addonDir, "Dockerfile"),
            Path.Combine(addonDir, "run.sh"),
            Path.Combine(addonDir, "DOCS.md"),
            Path.Combine(addonDir, "README.md"),
            Path.Combine(addonDir, "translations", "en.yaml"),
            Path.Combine(addonDir, "icon.png"),
        };

        foreach (string path in requiredFiles)
        {
            AssertTrue(File.Exists(path) && new FileInfo(path).Length > 0, $"Missing or empty HA add-on file: {path}");
        }

        byte[] brandIcon = File.ReadAllBytes(Path.Combine(repoRoot, "custom_components", "herald", "brand", "icon.png"));
        byte[] addonIcon = File.ReadAllBytes(Path.Combine(addonDir, "icon.png"));
        AssertTrue(brandIcon.SequenceEqual(addonIcon), "HA add-on icon.png must be byte-identical to custom_components/herald/brand/icon.png");

        string configYaml = File.ReadAllText(Path.Combine(addonDir, "config.yaml"));
        AssertTrue(configYaml.Contains("image: \"ghcr.io/iwinties/herald-tizen-installer-{arch}\"", StringComparison.Ordinal), "config.yaml must declare prebuilt per-arch image");
        AssertTrue(configYaml.Contains("ingress: true", StringComparison.Ordinal), "config.yaml must set ingress: true");
        AssertTrue(configYaml.Contains("ingress_port: 8099", StringComparison.Ordinal), "config.yaml must set ingress_port: 8099");
        AssertTrue(configYaml.Contains("host_network: true", StringComparison.Ordinal), "config.yaml must set host_network: true");
        AssertTrue(configYaml.Contains("boot: auto", StringComparison.Ordinal), "config.yaml must set boot: auto");

        // H1: Audit EVERY local COPY instruction in both Dockerfiles against its actual build context.
        AuditDockerfileCopyContext(Path.Combine(addonDir, "Dockerfile"), addonDir);
        AuditDockerfileCopyContext(Path.Combine(repoRoot, "tizen", "installer", "Dockerfile"), Path.Combine(repoRoot, "tizen", "installer"));

        string runSh = File.ReadAllText(Path.Combine(addonDir, "run.sh"));
        AssertTrue(runSh.Contains("--ingress", StringComparison.Ordinal), "run.sh must launch with --ingress");
        AssertTrue(runSh.Contains("--port 8099", StringComparison.Ordinal), "run.sh must bind port 8099");

        return Task.CompletedTask;
    }

    private static void AuditDockerfileCopyContext(string dockerfilePath, string contextDir)
    {
        string fullContext = Path.GetFullPath(contextDir);
        string[] lines = File.ReadAllLines(dockerfilePath);
        for (int i = 0; i < lines.Length; i++)
        {
            string trimmed = lines[i].Trim();
            if (trimmed.Length == 0 || trimmed.StartsWith('#'))
                continue;
            if (!trimmed.StartsWith("COPY ", StringComparison.OrdinalIgnoreCase))
                continue;

            string[] parts = trimmed.Split(' ', StringSplitOptions.RemoveEmptyEntries);
            bool hasFrom = false;
            var operands = new List<string>();
            for (int p = 1; p < parts.Length; p++)
            {
                if (parts[p].StartsWith("--from=", StringComparison.OrdinalIgnoreCase))
                    hasFrom = true;
                else if (parts[p].StartsWith("--", StringComparison.Ordinal))
                    continue;
                else
                    operands.Add(parts[p]);
            }

            if (hasFrom)
                continue;

            AssertTrue(operands.Count >= 2, $"{dockerfilePath}:{i + 1}: malformed COPY '{trimmed}'");
            for (int s = 0; s < operands.Count - 1; s++)
            {
                string src = operands[s].TrimEnd('/');
                string resolved = Path.GetFullPath(Path.Combine(fullContext, src));
                AssertTrue(
                    resolved.StartsWith(fullContext + Path.DirectorySeparatorChar, StringComparison.Ordinal) ||
                    string.Equals(resolved, fullContext, StringComparison.Ordinal),
                    $"{dockerfilePath}:{i + 1}: COPY source '{operands[s]}' escapes build context '{fullContext}'");
                AssertTrue(
                    File.Exists(resolved) || Directory.Exists(resolved),
                    $"{dockerfilePath}:{i + 1}: COPY source '{operands[s]}' does not exist in build context '{fullContext}'");
            }
        }
    }

    private static async Task TestReviewRegressionsAsync()
    {
        using var env = new TempTestDir();
        await using var sdbd = new MockSdbdServer();
        await using var certServer = new MockSamsungCertServer();
        string dataDir = Path.Combine(env.Dir, "data");
        string unsignedTpk = CreateSyntheticHeraldTpk(Path.Combine(env.Dir, "HeraldReceiver-0.5.0-unsigned.tpk"));
        byte[] originalTpkBytes = File.ReadAllBytes(unsignedTpk);

        await ProvisionProfileAsync(dataDir, "default", "TESTDUID0001", certServer).ConfigureAwait(false);

        // 1. H2 & Low #1: Standalone server rejects non-loopback bind (0.0.0.0) and unsupported IPv6 literal binds (::1, [::1])
        foreach (string rejectedBind in new[] { "0.0.0.0", "::1", "[::1]" })
        {
            bool bindRejected = false;
            try
            {
                await using var badServer = new WebWizardServer(new WebWizardOptions
                {
                    BindAddress = rejectedBind,
                    Port = 0,
                    DataDir = dataDir,
                    IngressMode = false
                });
                badServer.Start();
            }
            catch (ArgumentException)
            {
                bindRejected = true;
            }
            AssertTrue(bindRejected, $"Standalone WebWizardServer MUST reject bind '{rejectedBind}'");
        }

        // 2. H6: In-place `sign foo.tpk -o foo.tpk --duid WRONG_DUID` must fail closed AND preserve foo.tpk byte-for-byte
        string inPlaceTpk = Path.Combine(env.Dir, "in-place.tpk");
        File.Copy(unsignedTpk, inPlaceTpk, overwrite: true);
        var (badSignRc, _, _) = await RunCliAsync(
            new[]
            {
                "sign", inPlaceTpk, "-o", inPlaceTpk,
                "--data-dir", dataDir, "--profile", "default",
                "--duid", "WRONG_DUID_99999"
            },
            new CliRuntimeOptions()).ConfigureAwait(false);
        AssertEqual(1, badSignRc, "H6: sign with mismatched DUID must exit 1");
        AssertTrue(File.Exists(inPlaceTpk), "H6: Original input file MUST NOT be deleted on failed in-place sign");
        AssertTrue(File.ReadAllBytes(inPlaceTpk).SequenceEqual(originalTpkBytes),
            "H6: Original input file bytes MUST be preserved untouched on failed in-place sign");

        // 3. M3: Local --tpk install with wrong, empty, or bare --sha256 must fail closed BEFORE SDB push
        foreach (string[] badShaArgs in new[]
        {
            new[] { "install", "--tv", "127.0.0.1", "--tpk", unsignedTpk, "--sha256", new string('0', 64), "--data-dir", dataDir, "--sdb-port", sdbd.Port.ToString(), "--no-launch" },
            new[] { "install", "--tv", "127.0.0.1", "--tpk", unsignedTpk, "--sha256", "", "--data-dir", dataDir, "--sdb-port", sdbd.Port.ToString(), "--no-launch" },
            new[] { "install", "--tv", "127.0.0.1", "--tpk", unsignedTpk, "--sha256=", "--data-dir", dataDir, "--sdb-port", sdbd.Port.ToString(), "--no-launch" },
            new[] { "install", "--tv", "127.0.0.1", "--tpk", unsignedTpk, "--data-dir", dataDir, "--sdb-port", sdbd.Port.ToString(), "--no-launch", "--sha256" }
        })
        {
            var (badShaRc, _, badShaErr) = await RunCliAsync(
                badShaArgs,
                new CliRuntimeOptions { HeraldProbeTimeout = TimeSpan.Zero }).ConfigureAwait(false);
            AssertEqual(1, badShaRc, $"M3: invalid/empty --sha256 must fail closed ({string.Join(" ", badShaArgs)}): {badShaErr}");
            AssertEqual(0, sdbd.PushedFiles.Count, "M3: zero files may be pushed when --sha256 fails");
        }

        // 4. M5: Failed upload (sync FAIL) must STILL attempt remote cleanup via CleanTempAsync
        sdbd.SyncFailMessage = "No space left on device";
        var store = new CertificateProfileStore(dataDir);
        var workflow = new InstallerWorkflow(store);
        InstallResult failUpload = await workflow.RunInstallAsync(new InstallOptions
        {
            TvIp = "127.0.0.1",
            LocalTpkPath = unsignedTpk,
            SdbPort = sdbd.Port,
            NoLaunch = true,
            HeraldProbeTimeout = TimeSpan.Zero
        }).ConfigureAwait(false);
        sdbd.SyncFailMessage = null;
        AssertTrue(!failUpload.Success, "M5: sync FAIL upload must fail");
        AssertTrue(sdbd.RemovedFiles.Count >= 1, "M5: failed upload MUST still run remote CleanTempAsync cleanup");

        // 5. L2: Multipart boundary parser must not truncate binary payloads containing `abc--samplexyz`
        byte[] trickyBinary = Encoding.UTF8.GetBytes("abc--samplexyz\r\nmore-bytes\0\xFF--sample_not_end");
        string multipartStr =
            "--sample\r\n" +
            "Content-Disposition: form-data; name=\"file\"; filename=\"a.tpk\"\r\n" +
            "Content-Type: application/octet-stream\r\n\r\n";
        byte[] head = Encoding.ASCII.GetBytes(multipartStr);
        byte[] tail = Encoding.ASCII.GetBytes("\r\n--sample--\r\n");
        byte[] fullMultipart = new byte[head.Length + trickyBinary.Length + tail.Length];
        Buffer.BlockCopy(head, 0, fullMultipart, 0, head.Length);
        Buffer.BlockCopy(trickyBinary, 0, fullMultipart, head.Length, trickyBinary.Length);
        Buffer.BlockCopy(tail, 0, fullMultipart, head.Length + trickyBinary.Length, tail.Length);
        byte[] extracted = WebWizardServer.ExtractUploadedPayload("multipart/form-data; boundary=sample", fullMultipart, out _);
        AssertTrue(extracted.SequenceEqual(trickyBinary),
            $"L2: multipart payload was corrupted/truncated (got {extracted.Length} bytes, expected {trickyBinary.Length})");

        // 6. M2 (token expiry + flowId isolation), M6 (409 overlap + task cleanup), L1 (stale DUID vs tvIp), Nit (logLevel)
        int oauthPort = MockSamsungCertServer.AllocateFreePort();
        await using var wizard = new WebWizardServer(new WebWizardOptions
        {
            BindAddress = "127.0.0.1",
            Port = 0,
            DataDir = dataDir,
            IngressMode = false,
            LogLevel = "debug",
            CertEndpoints = certServer.CreateEndpoints($"http://localhost:{oauthPort}/signin/callback"),
            OAuthLoopbackPortOverride = oauthPort,
            DefaultSdbPort = sdbd.Port,
            HeraldProbeTimeout = TimeSpan.Zero
        });
        wizard.Start();
        using var http = new HttpClient();

        // Nit: logLevel exposed on /api/info
        string infoJson = await http.GetStringAsync($"{wizard.BaseUrl}/api/info").ConfigureAwait(false);
        using (var infoDoc = JsonDocument.Parse(infoJson))
        {
            AssertEqual("debug", infoDoc.RootElement.GetProperty("logLevel").GetString(), "Nit: /api/info logLevel");
        }

        // L1 frontend: app.js clears selectedTv on manualIp edits
        string appJs = await http.GetStringAsync($"{wizard.BaseUrl}/app.js").ConfigureAwait(false);
        AssertTrue(appJs.Contains("state.selectedTv = null", StringComparison.Ordinal),
            "L1: app.js must clear state.selectedTv when manualIp is edited");

        // L1 backend: POST /api/oauth/complete rejects mismatched tvIp + stale duid
        using (var staleReq = new HttpRequestMessage(HttpMethod.Post, $"{wizard.BaseUrl}/api/oauth/complete")
        {
            Content = new StringContent(JsonSerializer.Serialize(new
            {
                profile = "default",
                authorName = "HeraldTest",
                tvIp = "127.0.0.1",
                duid = "STALE_OTHER_TV_DUID",
                callbackInput = "http://localhost:4794/signin/callback?access_token=TOK_L1&userId=u1&inputEmailID=a%40b.com"
            }), Encoding.UTF8, "application/json")
        })
        {
            staleReq.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
            using var staleResp = await http.SendAsync(staleReq).ConfigureAwait(false);
            AssertEqual(HttpStatusCode.BadRequest, staleResp.StatusCode, "L1: mismatched tvIp + stale duid must return 400");
        }

        // M2: 1-second captured OAuth token expires cleanly & mismatched flowId cannot see it
        string flowId;
        using (var startDoc = await PostWizardJsonAsync(http, $"{wizard.BaseUrl}/api/oauth/start", new { mode = "loopback" }).ConfigureAwait(false))
        {
            flowId = startDoc.RootElement.GetProperty("flowId").GetString()!;
        }
        using (var cbResp = await http.GetAsync(
            $"http://127.0.0.1:{oauthPort}/signin/callback?access_token=SHORT_LIVED_TOK&userId=u_exp&expires_in=1").ConfigureAwait(false))
        {
            AssertEqual(HttpStatusCode.OK, cbResp.StatusCode, "Short-lived OAuth callback");
        }
        for (int i = 0; i < 30; i++)
        {
            string s = await http.GetStringAsync($"{wizard.BaseUrl}/api/oauth/status?flowId={flowId}").ConfigureAwait(false);
            if (s.Contains("\"captured\"", StringComparison.Ordinal)) break;
            await Task.Delay(50).ConfigureAwait(false);
        }
        string wrongFlowStatus = await http.GetStringAsync($"{wizard.BaseUrl}/api/oauth/status?flowId=other-flow-id").ConfigureAwait(false);
        AssertTrue(wrongFlowStatus.Contains("\"hasToken\":false", StringComparison.Ordinal),
            "M2: another flowId must NOT see captured token");

        await Task.Delay(1200).ConfigureAwait(false);
        string expiredStatus = await http.GetStringAsync($"{wizard.BaseUrl}/api/oauth/status?flowId={flowId}").ConfigureAwait(false);
        AssertTrue(expiredStatus.Contains("\"expired\"", StringComparison.Ordinal) &&
                   expiredStatus.Contains("\"hasToken\":false", StringComparison.Ordinal),
            $"M2: 1s token must expire after 1.2s, got: {expiredStatus}");

        using (var expCompleteReq = new HttpRequestMessage(HttpMethod.Post, $"{wizard.BaseUrl}/api/oauth/complete")
        {
            Content = new StringContent(JsonSerializer.Serialize(new
            {
                profile = "default",
                tvIp = "127.0.0.1",
                useCaptured = true,
                flowId
            }), Encoding.UTF8, "application/json")
        })
        {
            expCompleteReq.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
            using var expCompleteResp = await http.SendAsync(expCompleteReq).ConfigureAwait(false);
            AssertEqual(HttpStatusCode.BadRequest, expCompleteResp.StatusCode, "M2: completing expired OAuth token must return 400");
        }

        // M6: Overlapping install against the same TV returns 409 Conflict, and background task count drains to 0
        var gate = new ManualResetEventSlim(false);
        sdbd.CustomShellHandler = cmd =>
        {
            if (cmd.StartsWith("0 vd_appinstall ", StringComparison.Ordinal))
            {
                gate.Wait(TimeSpan.FromSeconds(5));
                return "install completed\n";
            }
            return string.Empty;
        };

        string firstJobId;
        using (var req1 = new HttpRequestMessage(HttpMethod.Post, $"{wizard.BaseUrl}/api/install?tvIp=127.0.0.1&profile=default&noLaunch=true")
        {
            Content = new ByteArrayContent(originalTpkBytes)
        })
        {
            req1.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
            req1.Content.Headers.ContentType = new MediaTypeHeaderValue("application/octet-stream");
            using var resp1 = await http.SendAsync(req1).ConfigureAwait(false);
            AssertEqual(HttpStatusCode.Accepted, resp1.StatusCode, "M6: first TV install should return 202");
            using var d1 = JsonDocument.Parse(await resp1.Content.ReadAsStringAsync().ConfigureAwait(false));
            firstJobId = d1.RootElement.GetProperty("jobId").GetString()!;
        }

        // M6 & Medium #3: Overlapping installs using identical OR equivalent TV address representations return 409 Conflict
        foreach (string equivTvIp in new[] { "127.0.0.1", "::ffff:127.0.0.1", "[::ffff:127.0.0.1]", "localhost", "127.1" })
        {
            using var req2 = new HttpRequestMessage(HttpMethod.Post, $"{wizard.BaseUrl}/api/install?tvIp={Uri.EscapeDataString(equivTvIp)}&profile=default&noLaunch=true")
            {
                Content = new ByteArrayContent(originalTpkBytes)
            };
            req2.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
            req2.Content.Headers.ContentType = new MediaTypeHeaderValue("application/octet-stream");
            using var resp2 = await http.SendAsync(req2).ConfigureAwait(false);
            AssertEqual(HttpStatusCode.Conflict, resp2.StatusCode, $"M6: overlapping install for equivalent TV '{equivTvIp}' must return 409 Conflict");
        }

        gate.Set();
        using (var done1 = await PollJobUntilDoneAsync(http, wizard.BaseUrl, firstJobId).ConfigureAwait(false))
        {
            AssertEqual("done", done1.RootElement.GetProperty("status").GetString(), "M6: gated install completes cleanly");
        }
        sdbd.CustomShellHandler = null;

        // Medium #2: Completing an older OAuth flow A while newer flow B is captured must NOT clear flow B!
        var flowAHitCert = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var releaseFlowA = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        int heldOnce = 0;
        certServer.OnRequestAsync = async _ =>
        {
            if (Interlocked.Exchange(ref heldOnce, 1) == 0)
            {
                flowAHitCert.TrySetResult();
                await releaseFlowA.Task.WaitAsync(TimeSpan.FromSeconds(5)).ConfigureAwait(false);
            }
        };

        string flowA;
        using (var docA = await PostWizardJsonAsync(http, $"{wizard.BaseUrl}/api/oauth/start", new { mode = "loopback" }).ConfigureAwait(false))
        {
            flowA = docA.RootElement.GetProperty("flowId").GetString()!;
        }
        using (var cbA = await http.GetAsync($"http://127.0.0.1:{oauthPort}/signin/callback?access_token=TOK_FLOW_A&userId=u_a&inputEmailID=a%40example.com").ConfigureAwait(false))
        {
            AssertEqual(HttpStatusCode.OK, cbA.StatusCode, "Flow A callback");
        }
        for (int i = 0; i < 30; i++)
        {
            string s = await http.GetStringAsync($"{wizard.BaseUrl}/api/oauth/status?flowId={flowA}").ConfigureAwait(false);
            if (s.Contains("\"captured\"", StringComparison.Ordinal)) break;
            await Task.Delay(30).ConfigureAwait(false);
        }

        Task<HttpResponseMessage> completeATask = Task.Run(async () =>
        {
            using var reqA = new HttpRequestMessage(HttpMethod.Post, $"{wizard.BaseUrl}/api/oauth/complete")
            {
                Content = new StringContent(JsonSerializer.Serialize(new
                {
                    profile = "default",
                    authorName = "HeraldTest",
                    tvIp = "127.0.0.1",
                    useCaptured = true,
                    flowId = flowA
                }), Encoding.UTF8, "application/json")
            };
            reqA.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
            return await http.SendAsync(reqA).ConfigureAwait(false);
        });

        await flowAHitCert.Task.WaitAsync(TimeSpan.FromSeconds(5)).ConfigureAwait(false);

        // Start & capture Flow B while Flow A is still provisioning!
        string flowB;
        using (var docB = await PostWizardJsonAsync(http, $"{wizard.BaseUrl}/api/oauth/start", new { mode = "loopback" }).ConfigureAwait(false))
        {
            flowB = docB.RootElement.GetProperty("flowId").GetString()!;
        }
        using (var cbB = await http.GetAsync($"http://127.0.0.1:{oauthPort}/signin/callback?access_token=TOK_FLOW_B&userId=u_b&inputEmailID=b%40example.com").ConfigureAwait(false))
        {
            AssertEqual(HttpStatusCode.OK, cbB.StatusCode, "Flow B callback");
        }
        for (int i = 0; i < 30; i++)
        {
            string s = await http.GetStringAsync($"{wizard.BaseUrl}/api/oauth/status?flowId={flowB}").ConfigureAwait(false);
            if (s.Contains("\"captured\"", StringComparison.Ordinal)) break;
            await Task.Delay(30).ConfigureAwait(false);
        }

        // Release Flow A and let it finish; Flow B MUST remain captured and complete with 200!
        releaseFlowA.TrySetResult();
        using (HttpResponseMessage respA = await completeATask.ConfigureAwait(false))
        {
            AssertEqual(HttpStatusCode.OK, respA.StatusCode, "Flow A complete should succeed");
        }
        certServer.OnRequestAsync = null;

        string statusBAfterA = await http.GetStringAsync($"{wizard.BaseUrl}/api/oauth/status?flowId={flowB}").ConfigureAwait(false);
        AssertTrue(statusBAfterA.Contains("\"captured\"", StringComparison.Ordinal) &&
                   statusBAfterA.Contains("\"hasToken\":true", StringComparison.Ordinal),
            $"M2: completing Flow A MUST NOT clear newer captured Flow B, got: {statusBAfterA}");

        using (var reqB = new HttpRequestMessage(HttpMethod.Post, $"{wizard.BaseUrl}/api/oauth/complete")
        {
            Content = new StringContent(JsonSerializer.Serialize(new
            {
                profile = "default",
                authorName = "HeraldTest",
                tvIp = "127.0.0.1",
                useCaptured = true,
                flowId = flowB
            }), Encoding.UTF8, "application/json")
        })
        {
            reqB.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
            using var respB = await http.SendAsync(reqB).ConfigureAwait(false);
            AssertEqual(HttpStatusCode.OK, respB.StatusCode, "M2: Flow B completion after Flow A finishes MUST return 200");
        }

        // Correction 4: Completing a loopback OAuth flow via manual paste with matching flowId MUST mark it completed and close listener
        string manualFlow;
        using (var docM = await PostWizardJsonAsync(http, $"{wizard.BaseUrl}/api/oauth/start", new { mode = "loopback" }).ConfigureAwait(false))
        {
            manualFlow = docM.RootElement.GetProperty("flowId").GetString()!;
        }
        using (var reqM = new HttpRequestMessage(HttpMethod.Post, $"{wizard.BaseUrl}/api/oauth/complete")
        {
            Content = new StringContent(JsonSerializer.Serialize(new
            {
                profile = "default",
                authorName = "HeraldTest",
                tvIp = "127.0.0.1",
                useCaptured = false,
                flowId = manualFlow,
                callbackInput = "http://localhost:4794/signin/callback?access_token=TOK_MANUAL_M&userId=u_m&inputEmailID=m%40example.com"
            }), Encoding.UTF8, "application/json")
        })
        {
            reqM.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
            using var respM = await http.SendAsync(reqM).ConfigureAwait(false);
            AssertEqual(HttpStatusCode.OK, respM.StatusCode, "Manual fallback with matching flowId should return 200");
        }
        string manualStatusAfter = await http.GetStringAsync($"{wizard.BaseUrl}/api/oauth/status?flowId={manualFlow}").ConfigureAwait(false);
        AssertTrue(manualStatusAfter.Contains("\"completed\"", StringComparison.Ordinal) &&
                   manualStatusAfter.Contains("\"hasToken\":false", StringComparison.Ordinal),
            $"Matching manual completion MUST mark flow completed and close listener, got: {manualStatusAfter}");

        // Correction 3 & M3: HTTP boundary rejects bare &sha256, empty &sha256=, duplicate/ambiguous sha256 queries, and JSON sha256:null / query conflicts with 400
        string validShaA = new('a', 64);
        string validShaB = new('b', 64);
        foreach (string badUploadQuery in new[]
        {
            "tvIp=127.0.0.1&profile=default&noLaunch=true&sha256",
            "tvIp=127.0.0.1&profile=default&noLaunch=true&sha256=",
            $"tvIp=127.0.0.1&profile=default&noLaunch=true&sha256={validShaA}&sha256=",
            $"tvIp=127.0.0.1&profile=default&noLaunch=true&sha256={validShaA}&sha256=invalid",
            $"tvIp=127.0.0.1&profile=default&noLaunch=true&sha256={validShaA}&sha256={validShaB}",
            $"tvIp=127.0.0.1&profile=default&noLaunch=true&sha256={validShaA}&sha256"
        })
        {
            using var badQReq = new HttpRequestMessage(HttpMethod.Post, $"{wizard.BaseUrl}/api/install?{badUploadQuery}")
            {
                Content = new ByteArrayContent(originalTpkBytes)
            };
            badQReq.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
            badQReq.Content.Headers.ContentType = new MediaTypeHeaderValue("application/octet-stream");
            using var badQResp = await http.SendAsync(badQReq).ConfigureAwait(false);
            AssertEqual(HttpStatusCode.BadRequest, badQResp.StatusCode, $"HTTP upload with '{badUploadQuery}' must return 400");
        }

        foreach (var (urlSuffix, jsonPayload, label) in new[]
        {
            ("/api/install", "{\"tvIp\":\"127.0.0.1\",\"profile\":\"default\",\"sha256\":null}", "JSON sha256:null"),
            ("/api/install?sha256", "{\"tvIp\":\"127.0.0.1\",\"profile\":\"default\"}", "JSON install with bare ?sha256"),
            ("/api/install?sha256=", "{\"tvIp\":\"127.0.0.1\",\"profile\":\"default\"}", "JSON install with empty ?sha256="),
            ($"/api/install?sha256={validShaA}", $"{{\"tvIp\":\"127.0.0.1\",\"profile\":\"default\",\"sha256\":\"{validShaB}\"}}", "JSON install with both query and JSON sha256"),
            ($"/api/install?sha256={validShaA}&sha256={validShaB}", "{\"tvIp\":\"127.0.0.1\",\"profile\":\"default\"}", "JSON install with duplicate ?sha256")
        })
        {
            using var badJsonReq = new HttpRequestMessage(HttpMethod.Post, $"{wizard.BaseUrl}{urlSuffix}")
            {
                Content = new StringContent(jsonPayload, Encoding.UTF8, "application/json")
            };
            badJsonReq.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
            using var badJsonResp = await http.SendAsync(badJsonReq).ConfigureAwait(false);
            AssertEqual(HttpStatusCode.BadRequest, badJsonResp.StatusCode, $"{label} must return 400");
        }

        // Wait briefly for removal of completed background tasks
        for (int i = 0; i < 40 && wizard.ActiveBackgroundTaskCount > 0; i++)
        {
            await Task.Delay(50).ConfigureAwait(false);
        }
        AssertEqual(0, wizard.ActiveBackgroundTaskCount, "M6: completed background tasks must self-remove");

        // Re-review regression: stress fast-finishing TrackBackgroundTask calls so TryRemove can never race ahead of add
        for (int i = 0; i < 500; i++)
        {
            wizard.TrackBackgroundTask(() => Task.CompletedTask);
        }
        for (int i = 0; i < 100 && wizard.ActiveBackgroundTaskCount > 0; i++)
        {
            await Task.Delay(20).ConfigureAwait(false);
        }
        AssertEqual(0, wizard.ActiveBackgroundTaskCount, "M6: 500 fast-finishing background tasks must all drain to 0");
    }

    private static async Task<JsonDocument> PostWizardJsonAsync(
        HttpClient http,
        string url,
        object payload,
        HttpStatusCode expectedStatus = HttpStatusCode.OK)
    {
        using var req = new HttpRequestMessage(HttpMethod.Post, url)
        {
            Content = new StringContent(JsonSerializer.Serialize(payload), Encoding.UTF8, "application/json")
        };
        req.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
        using var resp = await http.SendAsync(req).ConfigureAwait(false);
        string body = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
        AssertEqual(expectedStatus, resp.StatusCode, $"POST {url} unexpected status {(int)resp.StatusCode}: {body}");
        return JsonDocument.Parse(body);
    }

    private static async Task<JsonDocument> PollJobUntilDoneAsync(HttpClient http, string baseUrl, string jobId)
    {
        for (int i = 0; i < 100; i++)
        {
            string raw = await http.GetStringAsync($"{baseUrl}/api/jobs/{jobId}").ConfigureAwait(false);
            var doc = JsonDocument.Parse(raw);
            string? status = doc.RootElement.GetProperty("status").GetString();
            if (status is "done" or "failed")
            {
                return doc;
            }
            doc.Dispose();
            await Task.Delay(50).ConfigureAwait(false);
        }

        throw new TimeoutException($"Timed out waiting for install job {jobId} to finish.");
    }

    private static async Task ProvisionProfileAsync(
        string dataDir,
        string profileName,
        string duid,
        MockSamsungCertServer certServer)
    {
        var endpoints = certServer.CreateEndpoints();
        var store = new CertificateProfileStore(dataDir);
        using var http = new HttpClient();
        var caStore = new SamsungCaStore(endpoints);
        var certClient = new SamsungCertClient(http, endpoints);
        var oauth = new SamsungOAuthResult("MOCK_TOKEN_PROVISION", "uid_mock", "mock@example.com");
        await store.ProvisionOrExpandAsync(
            profileName,
            oauth,
            "HeraldTest",
            new[] { duid },
            SamsungPrivilegeLevel.Public,
            certClient,
            caStore,
            http).ConfigureAwait(false);
    }

    private static async Task<(int ExitCode, string StdOut, string StdErr)> RunCliAsync(
        string[] args,
        CliRuntimeOptions runtime)
    {
        using var outWriter = new StringWriter();
        using var errWriter = new StringWriter();
        int rc = await CliCommandRouter.RunAsync(
            args,
            runtime with { Out = outWriter, Error = errWriter }).ConfigureAwait(false);
        return (rc, outWriter.ToString(), errWriter.ToString());
    }

    private static async Task TestTizen4DeviceProfileWorkflowAsync()
    {
        AssertTrue(InstallerWorkflow.RequiresDeviceProfileXml("4.0"), "Tizen 4.0 requires device-profile.xml");
        AssertTrue(InstallerWorkflow.RequiresDeviceProfileXml("3.0"), "Tizen 3.0 requires device-profile.xml");
        AssertTrue(InstallerWorkflow.RequiresDeviceProfileXml("2.4"), "Tizen 2.4 requires device-profile.xml");
        AssertTrue(!InstallerWorkflow.RequiresDeviceProfileXml("5.0"), "Tizen 5.0 does not require device-profile.xml");
        AssertTrue(!InstallerWorkflow.RequiresDeviceProfileXml("9.0"), "Tizen 9.0 does not require device-profile.xml");
        AssertTrue(!InstallerWorkflow.RequiresDeviceProfileXml(null), "Null platform does not require device-profile.xml");

        using var env = new TempTestDir();
        await using var sdbd = new MockSdbdServer();
        sdbd.Capabilities["platform_version"] = "4.0";
        await using var certServer = new MockSamsungCertServer();
        string dataDir = Path.Combine(env.Dir, "data");
        string unsignedTpk4 = CreateSyntheticHeraldTpk(Path.Combine(env.Dir, "HeraldElm4-unsigned.tpk"), apiVersion: "4.0");

        await ProvisionProfileAsync(dataDir, "default", "TESTDUID0001", certServer).ConfigureAwait(false);
        var store = new CertificateProfileStore(dataDir);
        string deviceProfilePath = store.GetDeviceProfileXmlPath("default");
        AssertTrue(File.Exists(deviceProfilePath), "Provisioning must write device-profile.xml");

        var workflow = new InstallerWorkflow(store);
        InstallResult okResult = await workflow.RunInstallAsync(new InstallOptions
        {
            TvIp = "127.0.0.1",
            SdbPort = sdbd.Port,
            ProfileName = "default",
            LocalTpkPath = unsignedTpk4,
            NoLaunch = true,
            HeraldProbeTimeout = TimeSpan.Zero
        }).ConfigureAwait(false);

        AssertTrue(okResult.Success, $"Tizen 4.0 install with device-profile.xml failed: {okResult.Error}");
        AssertTrue(
            sdbd.PushedFiles.ContainsKey("/home/owner/share/tmp/sdk_tools/device-profile.xml"),
            "Tizen 4.0 install must push device-profile.xml to sdk_tools");
        AssertTrue(
            !sdbd.RemovedFiles.Contains("/home/owner/share/tmp/sdk_tools/device-profile.xml"),
            "device-profile.xml must remain on TV after install");

        // Deleting device-profile.xml must fail fast before pushing the package on Tizen 4.0
        File.Delete(deviceProfilePath);
        int pushesBefore = sdbd.PushedFiles.Count;
        InstallResult missingResult = await workflow.RunInstallAsync(new InstallOptions
        {
            TvIp = "127.0.0.1",
            SdbPort = sdbd.Port,
            ProfileName = "default",
            LocalTpkPath = unsignedTpk4,
            NoLaunch = true,
            HeraldProbeTimeout = TimeSpan.Zero
        }).ConfigureAwait(false);

        AssertTrue(!missingResult.Success, "Tizen 4.0 install without device-profile.xml must fail");
        AssertEqual(InstallerWorkflow.BlockerNeedsCertificate, missingResult.Blocker, "Missing device-profile.xml blocker");
        AssertEqual(pushesBefore, sdbd.PushedFiles.Count, "No package bytes pushed when device-profile.xml is missing");
    }

    private static async Task TestBootstrapProvisioningCliWorkflowAndWizardAsync()
    {
        using var env = new TempTestDir();
        await using var sdbd = new MockSdbdServer();
        await using var certServer = new MockSamsungCertServer();
        await using var restServer = new MockTvRestServer("QN65TEST", developerMode: "1", developerIp: "10.0.50.10");
        await using var heraldServer = new MockHeraldHttpsServer("0.5.0");

        string dataDir = Path.Combine(env.Dir, "data");
        string unsignedTpk = CreateSyntheticHeraldTpk(Path.Combine(env.Dir, "HeraldReceiver-0.5.0-unsigned.tpk"));
        await ProvisionProfileAsync(dataDir, "default", "TESTDUID0001", certServer).ConfigureAwait(false);

        // 1. Workflow install with EnableBootstrap=true -> hash-only res/bootstrap.json, zero secret in progress logs or .tpk
        var store = new CertificateProfileStore(dataDir);
        var workflow = new InstallerWorkflow(store);
        var progressMessages = new List<string>();
        InstallResult wfResult = await workflow.RunInstallAsync(
            new InstallOptions
            {
                TvIp = "127.0.0.1",
                SdbPort = sdbd.Port,
                RestPort = restServer.Port,
                HeraldPort = heraldServer.Port,
                ProfileName = "default",
                LocalTpkPath = unsignedTpk,
                EnableBootstrap = true,
                BootstrapClient = "Home Assistant",
                HeraldProbeTimeout = TimeSpan.FromSeconds(5)
            },
            onProgress: evt => progressMessages.Add(evt.Message)).ConfigureAwait(false);

        AssertTrue(wfResult.Success, $"Bootstrap workflow install failed: {wfResult.Error}");
        AssertTrue(!string.IsNullOrEmpty(wfResult.BootstrapSecret) && wfResult.BootstrapSecret!.StartsWith("hb_", StringComparison.Ordinal) && wfResult.BootstrapSecret.Length == 46,
            "Workflow must return 46-char hb_ bootstrap secret");
        string wfSecret = wfResult.BootstrapSecret!;
        AssertEqual(600, wfResult.BootstrapExpiresInSeconds ?? 0, "BootstrapExpiresInSeconds");
        AssertEqual("Home Assistant", wfResult.BootstrapClient, "BootstrapClient");

        foreach (string msg in progressMessages)
        {
            AssertTrue(!msg.Contains(wfSecret, StringComparison.Ordinal),
                "Plaintext bootstrap secret must NEVER appear in InstallProgressEvent messages");
        }

        KeyValuePair<string, byte[]> pushedTpk = sdbd.PushedFiles.First(kv => kv.Key.EndsWith(".tpk", StringComparison.Ordinal));
        string expectedHash = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes("bootstrap\0" + wfSecret))).ToLowerInvariant();
        using (var ms = new MemoryStream(pushedTpk.Value))
        using (var zip = new ZipArchive(ms, ZipArchiveMode.Read))
        {
            ZipArchiveEntry? bsEntry = zip.GetEntry("res/bootstrap.json");
            AssertTrue(bsEntry is not null, "Uploaded signed .tpk must contain res/bootstrap.json");
            using var reader = new StreamReader(bsEntry!.Open(), Encoding.UTF8);
            string bsJson = reader.ReadToEnd();
            AssertTrue(!bsJson.Contains(wfSecret, StringComparison.Ordinal),
                "Plaintext bootstrap secret must NEVER appear inside signed .tpk");
            using var bsDoc = JsonDocument.Parse(bsJson);
            AssertEqual(1, bsDoc.RootElement.GetProperty("v").GetInt32(), "bootstrap.json version");
            AssertEqual(expectedHash, bsDoc.RootElement.GetProperty("hash").GetString(), "bootstrap.json SHA-256 hash");
            AssertEqual("Home Assistant", bsDoc.RootElement.GetProperty("client").GetString(), "bootstrap.json bound client");
        }

        // 2. CLI install --bootstrap --bootstrap-client --json returns bootstrapSecret
        var (cliCode, cliOut, cliErr) = await RunCliAsync(
            new[]
            {
                "install", "--tv", "127.0.0.1",
                "--data-dir", dataDir,
                "--tpk", unsignedTpk,
                "--sdb-port", sdbd.Port.ToString(),
                "--rest-port", restServer.Port.ToString(),
                "--herald-port", heraldServer.Port.ToString(),
                "--bootstrap", "--bootstrap-client", "Home Assistant",
                "--json"
            },
            new CliRuntimeOptions { HeraldProbeTimeout = TimeSpan.FromSeconds(5) }).ConfigureAwait(false);
        AssertEqual(0, cliCode, $"CLI --bootstrap failed: {cliErr}");
        using (var cliDoc = JsonDocument.Parse(cliOut))
        {
            string? cliSecret = cliDoc.RootElement.GetProperty("bootstrapSecret").GetString();
            AssertTrue(!string.IsNullOrEmpty(cliSecret) && cliSecret!.StartsWith("hb_", StringComparison.Ordinal) && cliSecret.Length == 46,
                "CLI --json must return 46-char hb_ bootstrapSecret");
        }

        // 3. Web Wizard POST /api/install with bootstrap=true returns bootstrapSecret ONCE on first completed poll and wipes it on second poll
        int wizardPort = MockSamsungCertServer.AllocateFreePort();
        await using var wizard = new WebWizardServer(new WebWizardOptions
        {
            BindAddress = "127.0.0.1",
            Port = wizardPort,
            DataDir = dataDir,
            DefaultSdbPort = sdbd.Port,
            DefaultRestPort = restServer.Port,
            DefaultHeraldPort = heraldServer.Port,
            HeraldProbeTimeout = TimeSpan.FromSeconds(5)
        });
        wizard.Start();

        using var http = new HttpClient();
        string baseUrl = wizard.BaseUrl;
        byte[] tpkBytes = await File.ReadAllBytesAsync(unsignedTpk).ConfigureAwait(false);
        using var form = new MultipartFormDataContent();
        form.Add(new StringContent("127.0.0.1"), "tvIp");
        form.Add(new StringContent("default"), "profile");
        form.Add(new StringContent("true"), "bootstrap");
        form.Add(new StringContent("Home Assistant"), "bootstrapClient");
        form.Add(new ByteArrayContent(tpkBytes), "file", "Herald.tpk");
        using var uploadReq = new HttpRequestMessage(HttpMethod.Post, $"{baseUrl}/api/install") { Content = form };
        uploadReq.Headers.Add("X-Herald-Wizard", "1");
        using HttpResponseMessage uploadResp = await http.SendAsync(uploadReq).ConfigureAwait(false);
        AssertEqual(HttpStatusCode.Accepted, uploadResp.StatusCode, "Wizard bootstrap install must return 202");
        using var startDoc = JsonDocument.Parse(await uploadResp.Content.ReadAsStringAsync().ConfigureAwait(false));
        string jobId = startDoc.RootElement.GetProperty("jobId").GetString()!;

        using JsonDocument firstDone = await PollJobUntilDoneAsync(http, baseUrl, jobId).ConfigureAwait(false);
        AssertEqual("done", firstDone.RootElement.GetProperty("status").GetString(), "Wizard bootstrap job status");
        string? wizSecret = firstDone.RootElement.GetProperty("result").GetProperty("bootstrapSecret").GetString();
        AssertTrue(!string.IsNullOrEmpty(wizSecret) && wizSecret!.StartsWith("hb_", StringComparison.Ordinal) && wizSecret.Length == 46,
            "First completed GET /api/jobs/<id> poll must return one-time bootstrapSecret");

        // Second poll MUST NOT re-return bootstrapSecret (wiped on first read)
        string secondRaw = await http.GetStringAsync($"{baseUrl}/api/jobs/{jobId}").ConfigureAwait(false);
        using var secondDoc = JsonDocument.Parse(secondRaw);
        AssertTrue(!secondDoc.RootElement.GetProperty("result").TryGetProperty("bootstrapSecret", out JsonElement secondProp)
            || secondProp.ValueKind == JsonValueKind.Null,
            "Second GET /api/jobs/<id> poll must wipe bootstrapSecret");
        AssertTrue(!secondRaw.Contains(wizSecret!, StringComparison.Ordinal),
            "Second poll payload must not contain bootstrapSecret anywhere");
    }

    private static async Task TestRemovalWarningsAndNonDestructiveUpdatesAsync()
    {
        // 1. CLI help text covers removal data loss, original signing identity, in-place retention and default refusal.
        string? baselineHelp = null;
        foreach (string helpArg in new[] { "--help", "-h", "help" })
        {
            var (helpCode, helpOut, helpErr) = await RunCliAsync(
                new[] { helpArg },
                new CliRuntimeOptions()).ConfigureAwait(false);
            AssertEqual(0, helpCode, $"CLI {helpArg} exit code");
            AssertEqual(string.Empty, helpErr, $"CLI {helpArg} stderr");
            if (baselineHelp is null)
            {
                baselineHelp = helpOut;
            }
            else
            {
                AssertEqual(baselineHelp, helpOut, $"CLI {helpArg} output matches --help");
            }
        }

        AssertTrue(baselineHelp!.Contains("--reinstall-on-mismatch", StringComparison.Ordinal),
            "CLI help must document --reinstall-on-mismatch");
        AssertTrue(baselineHelp.Contains("herald-tizen-installer uninstall --tv <ip>", StringComparison.Ordinal),
            "CLI help must document uninstall command");
        AssertTrue(baselineHelp.Contains(
                "Removing Herald with uninstall or --reinstall-on-mismatch can erase this TV's original Free limits, settings and pairings.",
                StringComparison.Ordinal),
            "CLI help must warn that removal can erase original Free limits, settings and pairings");
        AssertTrue(baselineHelp.Contains(
                "Update in place with your original Author certificate profile to keep them.",
                StringComparison.Ordinal),
            "CLI help must explain original Author certificate profile and in-place retention");
        AssertTrue(baselineHelp.Contains(
                "By default, an Author certificate mismatch ([118, -22]) stops and leaves the existing TV app intact.",
                StringComparison.Ordinal),
            "CLI help must explain default non-destructive behavior on author mismatch");

        int helpNoteStart = baselineHelp.IndexOf("In-place updates and removal", StringComparison.Ordinal);
        AssertTrue(helpNoteStart > 0, "CLI help must include the in-place updates and removal note");
        string helpNote = baselineHelp[helpNoteStart..];
        AssertTrue(!helpNote.Contains(';', StringComparison.Ordinal) && !helpNote.Contains(':', StringComparison.Ordinal),
            "CLI help note must stay clear without semicolons or colons before explanations");

        // 2. Offline simulated TV storage plus MockSdbdServer proving in-place retention vs removal data loss.
        using var env = new TempTestDir();
        await using var sdbd = new MockSdbdServer();
        await using var certServer = new MockSamsungCertServer();
        await using var restServer = new MockTvRestServer("QN65WARN", developerMode: "1", developerIp: "127.0.0.1");
        await using var oldHeraldServer = new MockHeraldHttpsServer("0.4.12");
        await using var currentHeraldServer = new MockHeraldHttpsServer("0.5.0");

        string unsignedTpk = CreateSyntheticHeraldTpk(Path.Combine(env.Dir, "HeraldReceiver-0.5.0-unsigned.tpk"));
        byte[] tpkBytes = File.ReadAllBytes(unsignedTpk);
        await using var releaseServer = new MockGitHubReleaseServer("v0.11.0", "HeraldReceiver-0.5.0-unsigned.tpk", tpkBytes);

        string simTvDataDir = Path.Combine(env.Dir, "sim-tv-app-data");
        void SeedDisposableTvData()
        {
            Directory.CreateDirectory(simTvDataDir);
            File.WriteAllText(Path.Combine(simTvDataDir, "free-policy-v1.json"), "{\"v\":1,\"baseline\":\"existing\"}");
            File.WriteAllText(Path.Combine(simTvDataDir, "settings.json"), "{\"customLooks\":4,\"statusChips\":12}");
            File.WriteAllText(Path.Combine(simTvDataDir, "pairings.json"), "{\"clients\":[\"ha-home\"]}");
        }

        void AssertDisposableTvDataIntact(string context)
        {
            AssertTrue(Directory.Exists(simTvDataDir), $"{context}: TV data dir must survive");
            AssertEqual("{\"v\":1,\"baseline\":\"existing\"}",
                File.ReadAllText(Path.Combine(simTvDataDir, "free-policy-v1.json")),
                $"{context}: free-policy-v1.json");
            AssertEqual("{\"customLooks\":4,\"statusChips\":12}",
                File.ReadAllText(Path.Combine(simTvDataDir, "settings.json")),
                $"{context}: settings.json");
            AssertEqual("{\"clients\":[\"ha-home\"]}",
                File.ReadAllText(Path.Combine(simTvDataDir, "pairings.json")),
                $"{context}: pairings.json");
        }

        void AssertDisposableTvDataErased(string context)
        {
            AssertTrue(!Directory.Exists(simTvDataDir), $"{context}: simulated uninstall must erase disposable TV data");
        }

        int installCalls = 0;
        int uninstallCalls = 0;
        bool simulateAuthorMismatch = false;
        sdbd.CustomShellHandler = cmd =>
        {
            if (string.Equals(cmd, "0 getduid", StringComparison.Ordinal))
            {
                return "TESTDUID0001\n";
            }
            if (cmd.StartsWith("0 vd_appinstall ", StringComparison.Ordinal))
            {
                Interlocked.Increment(ref installCalls);
                return Volatile.Read(ref simulateAuthorMismatch)
                    ? "processing result : Author certificate not match [118, -22] failed\n"
                    : "install completed\n";
            }
            if (cmd.StartsWith("0 vd_appuninstall ", StringComparison.Ordinal))
            {
                Interlocked.Increment(ref uninstallCalls);
                Volatile.Write(ref simulateAuthorMismatch, false);
                if (Directory.Exists(simTvDataDir))
                {
                    Directory.Delete(simTvDataDir, recursive: true);
                }
                return "uninstall completed\n";
            }
            if (cmd.StartsWith("0 execute ", StringComparison.Ordinal))
            {
                return "successfully launched (pid: 4242)\n";
            }
            if (cmd.StartsWith("0 rmfile ", StringComparison.Ordinal))
            {
                sdbd.RemovedFiles.Enqueue(cmd.Substring("0 rmfile ".Length).Trim());
                return "rmfile ok\n";
            }
            return string.Empty;
        };

        string cliDataDir = Path.Combine(env.Dir, "cli-data");
        await ProvisionProfileAsync(cliDataDir, "default", "TESTDUID0001", certServer).ConfigureAwait(false);
        SeedDisposableTvData();

        var cliRuntime = new CliRuntimeOptions
        {
            ReleaseApiBaseUrl = releaseServer.BaseUrl,
            AllowLoopbackReleaseHttp = true,
            HeraldProbeTimeout = TimeSpan.FromSeconds(2)
        };

        // 2a. Normal CLI in-place update keeps disposable TV data with zero uninstalls.
        var (updRc, updOut, updErr) = await RunCliAsync(
            new[]
            {
                "update", "--tv", "127.0.0.1",
                "--data-dir", cliDataDir,
                "--sdb-port", sdbd.Port.ToString(),
                "--herald-port", currentHeraldServer.Port.ToString(),
                "--no-launch", "--json"
            },
            cliRuntime).ConfigureAwait(false);
        AssertEqual(0, updRc, $"CLI in-place update failed: {updErr}\n{updOut}");
        using (var doc = JsonDocument.Parse(updOut))
        {
            AssertTrue(doc.RootElement.GetProperty("success").GetBoolean(), "CLI in-place update should succeed");
            AssertTrue(!doc.RootElement.GetProperty("reinstalledAfterAuthorMismatch").GetBoolean(),
                "CLI in-place update must not reinstall after mismatch");
        }
        AssertEqual(0, Volatile.Read(ref uninstallCalls), "CLI in-place update must issue zero uninstalls");
        AssertTrue(Volatile.Read(ref installCalls) == 1, "CLI in-place update should issue one install");
        AssertDisposableTvDataIntact("CLI in-place update");

        // 2b. Author mismatch without --reinstall-on-mismatch fails closed on both update and install.
        Volatile.Write(ref simulateAuthorMismatch, true);
        foreach (string cmdName in new[] { "update", "install" })
        {
            var (refuseRc, refuseOut, _) = await RunCliAsync(
                new[]
                {
                    cmdName, "--tv", "127.0.0.1",
                    "--data-dir", cliDataDir,
                    "--sdb-port", sdbd.Port.ToString(),
                    "--herald-port", currentHeraldServer.Port.ToString(),
                    "--no-launch", "--json"
                },
                cliRuntime).ConfigureAwait(false);
            AssertEqual(1, refuseRc, $"CLI {cmdName} must fail closed on author mismatch by default");
            using var refuseDoc = JsonDocument.Parse(refuseOut);
            AssertEqual(InstallerWorkflow.BlockerAuthorCertMismatch,
                refuseDoc.RootElement.GetProperty("blocker").GetString(),
                $"CLI {cmdName} mismatch blocker");
            AssertEqual(0, Volatile.Read(ref uninstallCalls),
                $"CLI {cmdName} without --reinstall-on-mismatch must run zero uninstalls");
            AssertDisposableTvDataIntact($"CLI {cmdName} mismatch refusal");
        }

        // 2c. Explicit CLI --reinstall-on-mismatch opts into uninstall + reinstall and simulates data loss.
        var (optInRc, optInOut, optInErr) = await RunCliAsync(
            new[]
            {
                "install", "--tv", "127.0.0.1",
                "--data-dir", cliDataDir,
                "--sdb-port", sdbd.Port.ToString(),
                "--herald-port", currentHeraldServer.Port.ToString(),
                "--no-launch", "--reinstall-on-mismatch", "--json"
            },
            cliRuntime).ConfigureAwait(false);
        AssertEqual(0, optInRc, $"CLI --reinstall-on-mismatch failed: {optInErr}\n{optInOut}");
        using (var optInDoc = JsonDocument.Parse(optInOut))
        {
            AssertTrue(optInDoc.RootElement.GetProperty("reinstalledAfterAuthorMismatch").GetBoolean(),
                "CLI --reinstall-on-mismatch should report reinstalledAfterAuthorMismatch=true");
        }
        AssertEqual(1, Volatile.Read(ref uninstallCalls), "CLI --reinstall-on-mismatch runs exactly one uninstall");
        AssertDisposableTvDataErased("CLI --reinstall-on-mismatch");

        // 3. Automatic TV updates stay non-destructive on mismatch and preserve data on normal in-place update.
        SeedDisposableTvData();
        string autoDataDir = Path.Combine(env.Dir, "auto-data");
        await ProvisionProfileAsync(autoDataDir, "default", "TESTDUID0001", certServer).ConfigureAwait(false);
        int uninstallBeforeAuto = Volatile.Read(ref uninstallCalls);

        await using (var autoServer = new WebWizardServer(new WebWizardOptions
        {
            BindAddress = "127.0.0.1",
            Port = 0,
            DataDir = autoDataDir,
            DefaultRestPort = restServer.Port,
            DefaultHeraldPort = oldHeraldServer.Port,
            DefaultSdbPort = sdbd.Port,
            ReleaseApiBaseUrl = releaseServer.BaseUrl,
            AllowLoopbackReleaseHttp = true,
            HeraldProbeTimeout = TimeSpan.Zero
        }))
        {
            autoServer.Start();
            await autoServer.Updates.ConfigureAsync("127.0.0.1", "default", true, default).ConfigureAwait(false);

            using var http = new HttpClient();
            async Task<string> ReadAutoStatusAsync()
            {
                using var doc = JsonDocument.Parse(await http.GetStringAsync($"{autoServer.BaseUrl}/api/auto-updates").ConfigureAwait(false));
                return doc.RootElement.GetProperty("updates")[0].GetProperty("status").GetString()!;
            }

            DateTimeOffset checkTime = DateTimeOffset.UtcNow.AddMinutes(5);
            Volatile.Write(ref simulateAuthorMismatch, true);
            await autoServer.Updates.RunDueAsync(checkTime, default).ConfigureAwait(false);
            AssertEqual("attention", await ReadAutoStatusAsync().ConfigureAwait(false),
                "Automatic updates must fail closed on author mismatch");
            AssertEqual(uninstallBeforeAuto, Volatile.Read(ref uninstallCalls),
                "Automatic updates must never uninstall on author mismatch");
            AssertDisposableTvDataIntact("Automatic updates author mismatch refusal");

            Volatile.Write(ref simulateAuthorMismatch, false);
            await autoServer.Updates.RunDueAsync(checkTime.AddDays(2), default).ConfigureAwait(false);
            AssertEqual("updated", await ReadAutoStatusAsync().ConfigureAwait(false),
                "Automatic updates must succeed in place with original author profile");
            AssertEqual(uninstallBeforeAuto, Volatile.Read(ref uninstallCalls),
                "Automatic in-place update must run zero uninstalls");
            AssertDisposableTvDataIntact("Automatic in-place update");
        }

        // Exercise both wizard upload paths against the real web and workflow layers.
        // Keyboard, target changes and zero requests on cancellation run in installers-smoke.py.
        string wizardDataDir = Path.Combine(env.Dir, "wizard-data");
        await ProvisionProfileAsync(wizardDataDir, "default", "TESTDUID0001", certServer).ConfigureAwait(false);
        await using var wizard = new WebWizardServer(new WebWizardOptions
        {
            BindAddress = "127.0.0.1",
            Port = 0,
            DataDir = wizardDataDir,
            IngressMode = false,
            DefaultRestPort = restServer.Port,
            DefaultHeraldPort = currentHeraldServer.Port,
            DefaultSdbPort = sdbd.Port,
            ReleaseApiBaseUrl = releaseServer.BaseUrl,
            AllowLoopbackReleaseHttp = true,
            HeraldProbeTimeout = TimeSpan.FromSeconds(2),
            LocalLanIpsOverride = new[] { "127.0.0.1" }
        });
        wizard.Start();

        using var client = new HttpClient();
        async Task InstallAsync(bool upload = false, bool allowRemoval = false, bool expectMismatch = false)
        {
            string endpoint = $"{wizard.BaseUrl}/api/install";
            string jobId;
            if (upload)
            {
                string uri = $"{endpoint}?tvIp=127.0.0.1&profile=default&noLaunch=true&reinstallOnAuthorMismatch={allowRemoval.ToString().ToLowerInvariant()}";
                using var request = new HttpRequestMessage(HttpMethod.Post, uri) { Content = new ByteArrayContent(tpkBytes) };
                request.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
                request.Content.Headers.ContentType = new MediaTypeHeaderValue("application/octet-stream");
                using var reply = await client.SendAsync(request).ConfigureAwait(false);
                AssertEqual(HttpStatusCode.Accepted, reply.StatusCode, "Wizard accepts local package");
                using var result = JsonDocument.Parse(await reply.Content.ReadAsStringAsync().ConfigureAwait(false));
                jobId = result.RootElement.GetProperty("jobId").GetString()!;
            }
            else
            {
                using var result = await PostWizardJsonAsync(client, endpoint, new
                {
                    tvIp = "127.0.0.1", profile = "default", repo = "iwinties/herald",
                    noLaunch = true, autoUpdates = true, reinstallOnAuthorMismatch = allowRemoval
                }, HttpStatusCode.Accepted).ConfigureAwait(false);
                jobId = result.RootElement.GetProperty("jobId").GetString()!;
            }
            using var job = await PollJobUntilDoneAsync(client, wizard.BaseUrl, jobId).ConfigureAwait(false);
            AssertEqual(expectMismatch ? "failed" : "done", job.RootElement.GetProperty("status").GetString(), "Wizard job");
            if (expectMismatch)
                AssertEqual("AuthorCertificateMismatch", job.RootElement.GetProperty("blocker").GetString(), "Wizard refusal");
        }

        // Default release update must leave the saved data in place.
        SeedDisposableTvData();
        Volatile.Write(ref simulateAuthorMismatch, false);
        int uninstallBeforeCancel = Volatile.Read(ref uninstallCalls);
        int installBeforeWizard = Volatile.Read(ref installCalls);
        await InstallAsync().ConfigureAwait(false);
        AssertEqual(uninstallBeforeCancel, Volatile.Read(ref uninstallCalls),
            "Wizard normal in-place update must execute zero SDB uninstalls");
        AssertEqual(installBeforeWizard + 1, Volatile.Read(ref installCalls),
            "Wizard normal in-place update must execute one SDB install");
        AssertEqual(1, wizard.Updates.List().Length,
            "Wizard normal official update keeps default-on automatic updates");
        AssertDisposableTvDataIntact("Wizard normal in-place update");

        // 4b. Author mismatch with unchecked checkbox fails closed for both release install and local .tpk upload.
        Volatile.Write(ref simulateAuthorMismatch, true);
        int uninstallBeforeMismatchDefault = Volatile.Read(ref uninstallCalls);
        await InstallAsync(expectMismatch: true).ConfigureAwait(false);
        await InstallAsync(upload: true, expectMismatch: true).ConfigureAwait(false);
        AssertEqual(uninstallBeforeMismatchDefault, Volatile.Read(ref uninstallCalls),
            "Wizard unchecked mismatch option must execute zero SDB uninstalls");
        AssertDisposableTvDataIntact("Wizard unchecked mismatch refusal");

        // 4c. Explicit mismatch opt-in via release install uninstalls and reinstalls (simulated data loss).
        Volatile.Write(ref simulateAuthorMismatch, true);
        int uninstallBeforeReleaseOptIn = Volatile.Read(ref uninstallCalls);
        await InstallAsync(allowRemoval: true).ConfigureAwait(false);
        AssertEqual(uninstallBeforeReleaseOptIn + 1, Volatile.Read(ref uninstallCalls),
            "Wizard checked mismatch opt-in release install runs one SDB uninstall");
        AssertDisposableTvDataErased("Wizard mismatch opt-in release install");

        // 4d. Explicit mismatch opt-in via local .tpk upload uninstalls and reinstalls.
        SeedDisposableTvData();
        Volatile.Write(ref simulateAuthorMismatch, true);
        int uninstallBeforeUploadOptIn = Volatile.Read(ref uninstallCalls);
        await InstallAsync(upload: true, allowRemoval: true).ConfigureAwait(false);
        AssertEqual(uninstallBeforeUploadOptIn + 1, Volatile.Read(ref uninstallCalls),
            "Wizard checked mismatch opt-in local upload runs one SDB uninstall");
        AssertDisposableTvDataErased("Wizard mismatch opt-in local upload");

        // 4e. Explicit confirmation on uninstall panel removes Herald and simulates data loss.
        SeedDisposableTvData();
        Volatile.Write(ref simulateAuthorMismatch, false);
        int uninstallBeforeConfirm = Volatile.Read(ref uninstallCalls);
        using var removal = await PostWizardJsonAsync(client, $"{wizard.BaseUrl}/api/tv/uninstall",
            new { tvIp = "127.0.0.1" }).ConfigureAwait(false);
        AssertEqual(uninstallBeforeConfirm + 1, Volatile.Read(ref uninstallCalls),
            "Wizard confirmed uninstall must execute one SDB uninstall");
        AssertDisposableTvDataErased("Wizard confirmed uninstall");
    }

    private static async Task SdbHardening_AuthEnrollmentReuseLazyKeyAndRtlProbeAsync()
    {
        using var env = new TempTestDir();
        await using var certServer = new MockSamsungCertServer();
        await using var heraldServer = new MockHeraldHttpsServer("0.5.0");
        string unsignedTpk = CreateSyntheticHeraldTpk(Path.Combine(env.Dir, "HeraldReceiver-0.5.0-unsigned.tpk"));

        // 1. Non-AUTH TV: CLI status and InstallerWorkflow must NOT create <dataDir>/sdb.key.
        string nonAuthDataDir = Path.Combine(env.Dir, "non-auth-data");
        await using (var plainSdbd = new MockSdbdServer())
        await using (var plainRest = new MockTvRestServer("QN65PLAIN", developerMode: "1", developerIp: "192.0.2.50"))
        {
            var (plainStatusCode, plainStatusOut, plainStatusErr) = await RunCliAsync(
                new[]
                {
                    "status", "--tv", "127.0.0.1",
                    "--data-dir", nonAuthDataDir,
                    "--rest-port", plainRest.Port.ToString(),
                    "--herald-port", heraldServer.Port.ToString(),
                    "--sdb-port", plainSdbd.Port.ToString(),
                    "--json"
                },
                new CliRuntimeOptions
                {
                    LocalLanIpsOverride = new[] { "192.0.2.50" }
                }).ConfigureAwait(false);
            AssertEqual(0, plainStatusCode, $"Non-AUTH CLI status failed: {plainStatusErr}");
            using (var doc = JsonDocument.Parse(plainStatusOut))
            {
                AssertEqual("Ready", doc.RootElement.GetProperty("tv").GetProperty("readiness").GetProperty("state").GetString(), "Non-AUTH readiness");
                AssertEqual("TESTDUID0001", doc.RootElement.GetProperty("tv").GetProperty("duid").GetString(), "Non-AUTH DUID");
            }

            await ProvisionProfileAsync(nonAuthDataDir, "default", "TESTDUID0001", certServer).ConfigureAwait(false);
            var plainWorkflow = new InstallerWorkflow(new CertificateProfileStore(nonAuthDataDir));
            InstallResult plainInstall = await plainWorkflow.RunInstallAsync(new InstallOptions
            {
                TvIp = "127.0.0.1",
                LocalTpkPath = unsignedTpk,
                SdbPort = plainSdbd.Port,
                RestPort = plainRest.Port,
                HeraldPort = heraldServer.Port,
                NoLaunch = true,
                HeraldProbeTimeout = TimeSpan.Zero
            }).ConfigureAwait(false);
            AssertTrue(plainInstall.Success, $"Non-AUTH workflow install failed: {plainInstall.Error}");
            AssertTrue(!File.Exists(SdbAuthKeyStore.GetKeyPath(nonAuthDataDir)),
                "Non-AUTH workflow/status flow must NOT create <dataDir>/sdb.key");
        }

        // 2. AUTH-requiring TV: first connect enrolls key once (0600 on Unix), subsequent CLI/Workflow/WebWizard calls reuse it via signature.
        string authDataDir = Path.Combine(env.Dir, "auth-data");
        string expectedKeyPath = SdbAuthKeyStore.GetKeyPath(authDataDir);
        await using var authSdbd = new MockSdbdServer { AuthMode = MockSdbAuthMode.RequirePublicKeyEnrollment };
        await using var authRest = new MockTvRestServer("QN65AUTH", developerMode: "1", developerIp: "192.0.2.50");

        var (authStatusCode, authStatusOut, authStatusErr) = await RunCliAsync(
            new[]
            {
                "status", "--tv", "127.0.0.1",
                "--data-dir", authDataDir,
                "--rest-port", authRest.Port.ToString(),
                "--herald-port", heraldServer.Port.ToString(),
                "--sdb-port", authSdbd.Port.ToString(),
                "--json"
            },
            new CliRuntimeOptions
            {
                LocalLanIpsOverride = new[] { "192.0.2.50" }
            }).ConfigureAwait(false);
        AssertEqual(0, authStatusCode, $"AUTH CLI status failed: {authStatusErr}");
        using (var doc = JsonDocument.Parse(authStatusOut))
        {
            AssertEqual("Ready", doc.RootElement.GetProperty("tv").GetProperty("readiness").GetProperty("state").GetString(), "AUTH status readiness");
            AssertEqual("TESTDUID0001", doc.RootElement.GetProperty("tv").GetProperty("duid").GetString(), "AUTH status DUID");
        }

        AssertTrue(File.Exists(expectedKeyPath), "AUTH handshake must lazily create <dataDir>/sdb.key");
        if (!OperatingSystem.IsWindows())
        {
            UnixFileMode mode = File.GetUnixFileMode(expectedKeyPath);
            AssertEqual(UnixFileMode.UserRead | UnixFileMode.UserWrite, mode, "sdb.key must have 0600 permissions on Unix");
        }
        AssertEqual(1, authSdbd.AuthorizedPublicKeyBlobs.Count, "First AUTH connection must enroll exactly one host public key");
        string enrolledPem = File.ReadAllText(expectedKeyPath);

        // Require pre-enrolled signed key only for all subsequent connections (no re-enrollment permitted).
        authSdbd.AuthMode = MockSdbAuthMode.RequireSignedKnownKey;
        while (authSdbd.ObservedAuthCommands.TryDequeue(out _)) { }

        await ProvisionProfileAsync(authDataDir, "default", "TESTDUID0001", certServer).ConfigureAwait(false);
        var authWorkflow = new InstallerWorkflow(new CertificateProfileStore(authDataDir));
        InstallResult authInstall = await authWorkflow.RunInstallAsync(new InstallOptions
        {
            TvIp = "127.0.0.1",
            LocalTpkPath = unsignedTpk,
            SdbPort = authSdbd.Port,
            RestPort = authRest.Port,
            HeraldPort = heraldServer.Port,
            NoLaunch = true,
            HeraldProbeTimeout = TimeSpan.Zero
        }).ConfigureAwait(false);
        AssertTrue(authInstall.Success, $"AUTH InstallerWorkflow.RunInstallAsync failed: {authInstall.Error}");
        AssertEqual("TESTDUID0001", authInstall.Duid, "AUTH workflow DUID");
        AssertEqual(1, authSdbd.AuthorizedPublicKeyBlobs.Count, "Workflow must reuse enrolled key without adding a second key");
        AssertEqual(enrolledPem, File.ReadAllText(expectedKeyPath), "sdb.key file contents must remain unchanged");

        await using var wizard = new WebWizardServer(new WebWizardOptions
        {
            BindAddress = "127.0.0.1",
            Port = 0,
            DataDir = authDataDir,
            DefaultRestPort = authRest.Port,
            DefaultHeraldPort = heraldServer.Port,
            DefaultSdbPort = authSdbd.Port,
            HeraldProbeTimeout = TimeSpan.FromSeconds(2),
            LocalLanIpsOverride = new[] { "192.0.2.50" }
        });
        wizard.Start();

        using var http = new HttpClient();
        using (var probeDoc = await PostWizardJsonAsync(http, $"{wizard.BaseUrl}/api/probe", new
        {
            ip = "127.0.0.1",
            probeSdb = true
        }).ConfigureAwait(false))
        {
            JsonElement tvEl = probeDoc.RootElement.GetProperty("tv");
            AssertEqual("Ready", tvEl.GetProperty("readiness").GetProperty("state").GetString(), "WebWizard AUTH probe readiness");
            AssertEqual("TESTDUID0001", tvEl.GetProperty("duid").GetString(), "WebWizard AUTH probe DUID");
        }

        using (var launchDoc = await PostWizardJsonAsync(http, $"{wizard.BaseUrl}/api/tv/launch", new
        {
            tvIp = "127.0.0.1"
        }).ConfigureAwait(false))
        {
            AssertTrue(launchDoc.RootElement.GetProperty("success").GetBoolean(), "WebWizard AUTH launch must succeed");
        }

        AssertEqual(1, authSdbd.AuthorizedPublicKeyBlobs.Count, "WebWizard probe + launch must reuse single enrolled key");
        AssertTrue(!authSdbd.ObservedAuthCommands.Contains(SdbProtocol.AuthRsaPublicKey),
            "Signed-known-key reuse across workflow/probe/launch must never re-send AUTH_RSAPUBLICKEY");
        AssertTrue(authSdbd.ObservedAuthCommands.Contains(SdbProtocol.AuthSignature),
            "Signed-known-key reuse must authenticate via AUTH_SIGNATURE");

        // 3. WebWizard POST /api/probe with RTL-reversed Developer Mode Host PC IP ("50.2.0.192" vs local "192.0.2.50").
        await using var rtlRest = new MockTvRestServer("QN65RTL", developerMode: "1", developerIp: "50.2.0.192");
        using (var rtlDoc = await PostWizardJsonAsync(http, $"{wizard.BaseUrl}/api/probe", new
        {
            ip = "127.0.0.1",
            probeSdb = false,
            restPort = rtlRest.Port
        }).ConfigureAwait(false))
        {
            JsonElement readiness = rtlDoc.RootElement.GetProperty("tv").GetProperty("readiness");
            AssertEqual("WrongHostIp", readiness.GetProperty("state").GetString(), "RTL-reversed IP must keep WrongHostIp state");
            string summary = readiness.GetProperty("summary").GetString() ?? string.Empty;
            AssertTrue(summary.Contains("reverse order", StringComparison.OrdinalIgnoreCase),
                $"RTL summary must mention reverse order (got '{summary}')");
            AssertTrue(summary.Contains("50.2.0.192", StringComparison.Ordinal) &&
                       summary.Contains("192.0.2.50", StringComparison.Ordinal),
                $"RTL summary must include both reversed and expected IPs (got '{summary}')");

            string instructionsJoined = string.Join(
                "\n",
                readiness.GetProperty("instructions").EnumerateArray().Select(e => e.GetString() ?? string.Empty));
            AssertTrue(instructionsJoined.Contains("\u206650 | 2 | 0 | 192\u2069", StringComparison.Ordinal),
                $"RTL instructions must include LRI/PDI-isolated reversed boxes (got '{instructionsJoined}')");
            AssertTrue(instructionsJoined.Contains("\u2066192 | 0 | 2 | 50\u2069", StringComparison.Ordinal),
                $"RTL instructions must include LRI/PDI-isolated LTR boxes (got '{instructionsJoined}')");
        }
    }

    private static string CreateSyntheticHeraldTpk(string destPath, string apiVersion = "9.0")
    {
        string manifestXml = $$"""
            <?xml version="1.0" encoding="UTF-8"?>
            <manifest xmlns="http://tizen.org/ns/packages" package="co.tbrkr.herald" version="0.5.0" api-version="{{apiVersion}}">
              <profile name="tv"/>
              <ui-application appid="co.tbrkr.herald.tv" exec="Herald.Receiver.Tizen.dll" type="dotnet" multiple="false" taskmanage="true">
                <label>Herald</label>
                <icon>Herald.png</icon>
              </ui-application>
              <privileges>
                <privilege>http://tizen.org/privilege/window.priority.set</privilege>
                <privilege>http://tizen.org/privilege/internet</privilege>
                <privilege>http://tizen.org/privilege/appmanager.launch</privilege>
              </privileges>
            </manifest>
            """;

        using var fs = File.Create(destPath);
        using var zip = new ZipArchive(fs, ZipArchiveMode.Create, leaveOpen: false);
        WriteZipText(zip, "tizen-manifest.xml", manifestXml);
        WriteZipText(zip, "Herald.Receiver.Tizen.deps.json", "{\"libraries\":{}}");
        WriteZipBytes(zip, "bin/Herald.Receiver.Tizen.dll", Encoding.ASCII.GetBytes("MZ_SYNTHETIC_HERALD_DLL"));
        WriteZipBytes(zip, "shared/res/Herald.png", new byte[] { 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A });
        WriteZipBytes(zip, "res/fonts/mdi.ttf", Encoding.ASCII.GetBytes("SYNTHETIC_FONT"));
        WriteZipText(zip, "res/licenses/mdi_license.txt", "Apache-2.0\n");
        WriteZipText(zip, "res/web/webrtc.html", "<!doctype html><title>Herald</title>\n");
        return destPath;
    }

    private static void WriteZipText(ZipArchive zip, string name, string text) =>
        WriteZipBytes(zip, name, Encoding.UTF8.GetBytes(text));

    private static void WriteZipBytes(ZipArchive zip, string name, byte[] bytes)
    {
        ZipArchiveEntry entry = zip.CreateEntry(name, CompressionLevel.Optimal);
        entry.ExternalAttributes = unchecked((int)(0x81A4u << 16));
        using Stream s = entry.Open();
        s.Write(bytes, 0, bytes.Length);
    }

    private static string FindRepoRoot()
    {
        DirectoryInfo? dir = new(AppContext.BaseDirectory);
        while (dir is not null)
        {
            if (Directory.Exists(Path.Combine(dir.FullName, "tizen", "installer", "ha-addon")) &&
                File.Exists(Path.Combine(dir.FullName, "custom_components", "herald", "brand", "icon.png")))
            {
                return dir.FullName;
            }
            dir = dir.Parent;
        }

        throw new DirectoryNotFoundException("Could not locate herald repository root from test base directory.");
    }

    // good-test: remote Gladys and Home Assistant users only see bare http://localhost:4794/signin/callback
    // in the address bar because Samsung sends the token in an HTTP POST body.
    private static async Task TestRemoteOAuthCaptureBareUrlAndIngressLoopbackAsync()
    {
        using var env = new TempTestDir();
        await using var sdbd = new MockSdbdServer();
        await using var certServer = new MockSamsungCertServer();
        using var http = new HttpClient();

        // 1. CLI `cert capture` default mode returns a copyable browser page without printing the token to stdout
        int capPort1 = MockSamsungCertServer.AllocateFreePort();
        var capListening1 = new TaskCompletionSource<Uri>(TaskCreationOptions.RunContinuationsAsynchronously);
        var capTask1 = RunCliAsync(
            new[] { "cert", "capture", "--timeout", "15" },
            new CliRuntimeOptions
            {
                CertEndpoints = certServer.CreateEndpoints($"http://127.0.0.1:{capPort1}/signin/callback"),
                OAuthLoopbackPortOverride = capPort1,
                DisableBrowserLaunch = true,
                OnOAuthLoopbackListening = uri => capListening1.TrySetResult(uri)
            });

        Uri capUri1 = await capListening1.Task.WaitAsync(TimeSpan.FromSeconds(5)).ConfigureAwait(false);
        using var post1 = new FormUrlEncodedContent(new Dictionary<string, string>
        {
            ["state"] = "accountcheckdogeneratedstatetext",
            ["code"] = "{\"access_token\": \"CAP+TOK_SECRET_1\", \"userId\": \"uid_cap_1\", \"inputEmailID\": \"cap+tag@example.com\"}"
        });
        using HttpResponseMessage resp1 = await http.PostAsync(capUri1, post1).ConfigureAwait(false);
        AssertEqual(HttpStatusCode.OK, resp1.StatusCode, "cert capture HTML status");
        string capHtml = await resp1.Content.ReadAsStringAsync().ConfigureAwait(false);
        AssertTrue(capHtml.Contains("Samsung sign-in ready", StringComparison.Ordinal), "cert capture HTML heading");
        AssertTrue(capHtml.Contains("Copy sign-in response", StringComparison.Ordinal), "cert capture copy button");
        AssertTrue(capHtml.Contains("CAP+TOK_SECRET_1", StringComparison.Ordinal), "cert capture HTML preserves + in token");
        AssertTrue(capHtml.Contains("cap+tag@example.com", StringComparison.Ordinal), "cert capture HTML preserves + in email");
        AssertTrue(capHtml.Contains("Ctrl+C", StringComparison.Ordinal), "cert capture HTML includes manual copy fallback message");
        Match taMatch = Regex.Match(capHtml, @"<textarea[^>]*>([^<]*)</textarea>", RegexOptions.Singleline);
        AssertTrue(taMatch.Success, "cert capture HTML must contain textarea payload");
        SamsungOAuthResult roundTripHtml = SamsungOAuthFlow.ParseCallbackInput(WebUtility.HtmlDecode(taMatch.Groups[1].Value));
        AssertEqual("CAP+TOK_SECRET_1", roundTripHtml.AccessToken, "cert capture textarea round-trip token");
        AssertEqual("cap+tag@example.com", roundTripHtml.Email, "cert capture textarea round-trip email");

        var (capRc1, capOut1, capErr1) = await capTask1.ConfigureAwait(false);
        AssertEqual(0, capRc1, $"cert capture default exit failed: {capErr1}");
        AssertTrue(!capOut1.Contains("CAP+TOK_SECRET_1", StringComparison.Ordinal), "default cert capture must not print token to stdout");

        // 1b. CLI cert login error redaction: malformed colon row containing `&error=SECRET` must never leak to stderr
        var (errCliRc, _, errCliStderr) = await RunCliAsync(
            new[] { "cert", "login", "--duid", "TESTDUID0001", "--manual-callback", "error=CLI_SECRET_MARKER_99" },
            new CliRuntimeOptions { CertEndpoints = certServer.CreateEndpoints() }).ConfigureAwait(false);
        AssertEqual(1, errCliRc, "error callback must fail");
        AssertTrue(!errCliStderr.Contains("CLI_SECRET_MARKER_99", StringComparison.Ordinal), "CLI stderr must never echo callback error token");

        // 2. CLI `cert capture --json` outputs JSON accepted directly by ParseCallbackInput
        int capPort2 = MockSamsungCertServer.AllocateFreePort();
        var capListening2 = new TaskCompletionSource<Uri>(TaskCreationOptions.RunContinuationsAsynchronously);
        var capTask2 = RunCliAsync(
            new[] { "cert", "capture", "--json", "--timeout", "15" },
            new CliRuntimeOptions
            {
                CertEndpoints = certServer.CreateEndpoints($"http://127.0.0.1:{capPort2}/signin/callback"),
                OAuthLoopbackPortOverride = capPort2,
                DisableBrowserLaunch = true,
                OnOAuthLoopbackListening = uri => capListening2.TrySetResult(uri)
            });

        Uri capUri2 = await capListening2.Task.WaitAsync(TimeSpan.FromSeconds(5)).ConfigureAwait(false);
        using var post2 = new FormUrlEncodedContent(new Dictionary<string, string>
        {
            ["code"] = "{\"access_token\":\"CAP_TOK_JSON_2\",\"userId\":\"uid_cap_2\",\"inputEmailID\":\"cap2%40example.com\"}"
        });
        using HttpResponseMessage resp2 = await http.PostAsync(capUri2, post2).ConfigureAwait(false);
        AssertEqual(HttpStatusCode.OK, resp2.StatusCode, "cert capture --json HTML status");

        var (capRc2, capOut2, capErr2) = await capTask2.ConfigureAwait(false);
        AssertEqual(0, capRc2, $"cert capture --json exit failed: {capErr2}");
        SamsungOAuthResult parsedCaptured = SamsungOAuthFlow.ParseCallbackInput(capOut2);
        AssertEqual("CAP_TOK_JSON_2", parsedCaptured.AccessToken, "cert capture --json round-trip token");
        AssertEqual("uid_cap_2", parsedCaptured.UserId, "cert capture --json round-trip userId");
        AssertEqual("cap2@example.com", parsedCaptured.Email, "cert capture --json round-trip email");

        // 3. WebWizardServer in Ingress mode: bare URL returns 400 code=bare_callback_url; Copy as cURL succeeds; best-effort loopback works
        int ingressOAuthPort = MockSamsungCertServer.AllocateFreePort();
        await using var wizard = new WebWizardServer(new WebWizardOptions
        {
            BindAddress = "127.0.0.1",
            Port = 0,
            DataDir = Path.Combine(env.Dir, "ingress-data"),
            IngressMode = true,
            IngressAllowedRemoteIps = new[] { "127.0.0.1" },
            CertEndpoints = certServer.CreateEndpoints($"http://localhost:{ingressOAuthPort}/signin/callback"),
            OAuthLoopbackPortOverride = ingressOAuthPort,
            DefaultSdbPort = sdbd.Port,
            HeraldProbeTimeout = TimeSpan.Zero
        });
        wizard.Start();

        // 3a-0. Wizard UI uses multiline textarea (preserving newlines for raw HTTP POST / Form Data rows) and stops polling on completion
        string wizHtml = await http.GetStringAsync($"{wizard.BaseUrl}/").ConfigureAwait(false);
        string wizJs = await http.GetStringAsync($"{wizard.BaseUrl}/app.js").ConfigureAwait(false);
        AssertTrue(wizHtml.Contains("<textarea id=\"callbackInput\"", StringComparison.Ordinal), "callbackInput must be a multiline textarea");
        AssertTrue(wizHtml.Contains("spellcheck=\"false\"", StringComparison.Ordinal), "callbackInput must disable spellcheck");
        AssertTrue(wizJs.Contains("stopOAuthPolling()", StringComparison.Ordinal) && wizJs.Contains("st.state === \"completed\"", StringComparison.Ordinal),
            "app.js must stop OAuth polling on manual completion and completed status");

        // 3a-1. Wizard HTTP 400 error redaction: callback error token must never echo in HTTP 400 JSON
        using (var errReq = new HttpRequestMessage(HttpMethod.Post, $"{wizard.BaseUrl}/api/oauth/complete")
        {
            Content = new StringContent(JsonSerializer.Serialize(new
            {
                tvIp = "127.0.0.1",
                callbackInput = "error=WIZ_SECRET_MARKER_88",
                profile = "default",
                authorName = "Herald"
            }), Encoding.UTF8, "application/json")
        })
        {
            errReq.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
            using HttpResponseMessage errResp = await http.SendAsync(errReq).ConfigureAwait(false);
            AssertEqual(HttpStatusCode.BadRequest, errResp.StatusCode, "error callback must return 400");
            string errBody = await errResp.Content.ReadAsStringAsync().ConfigureAwait(false);
            AssertTrue(!errBody.Contains("WIZ_SECRET_MARKER_88", StringComparison.Ordinal), "Wizard 400 JSON must never echo callback error token");
        }

        // 3a. Bare http://localhost:4794/signin/callback -> 400 with code=bare_callback_url
        using (var bareReq = new HttpRequestMessage(HttpMethod.Post, $"{wizard.BaseUrl}/api/oauth/complete")
        {
            Content = new StringContent(JsonSerializer.Serialize(new
            {
                tvIp = "127.0.0.1",
                callbackInput = "http://localhost:4794/signin/callback",
                profile = "default",
                authorName = "Herald"
            }), Encoding.UTF8, "application/json")
        })
        {
            bareReq.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
            using HttpResponseMessage bareResp = await http.SendAsync(bareReq).ConfigureAwait(false);
            AssertEqual(HttpStatusCode.BadRequest, bareResp.StatusCode, "bare callback URL must return 400");
            using var bareDoc = JsonDocument.Parse(await bareResp.Content.ReadAsStringAsync().ConfigureAwait(false));
            AssertEqual("bare_callback_url", bareDoc.RootElement.GetProperty("code").GetString(), "bare callback error code");
        }

        // 3b. DevTools Copy as cURL succeeds through /api/oauth/complete
        string encodedCode = Uri.EscapeDataString("{\"access_token\":\"CURL_WIZ_TOK\",\"userId\":\"uid_curl\",\"inputEmailID\":\"curl%40example.com\"}");
        string copyAsCurl = $"curl 'http://localhost:4794/signin/callback' -H 'Content-Type: application/x-www-form-urlencoded' --data-raw 'state=ok&code={encodedCode}'";
        using (var curlDoc = await PostWizardJsonAsync(http, $"{wizard.BaseUrl}/api/oauth/complete", new
        {
            tvIp = "127.0.0.1",
            callbackInput = copyAsCurl,
            profile = "default",
            authorName = "Herald"
        }).ConfigureAwait(false))
        {
            AssertEqual("Valid", curlDoc.RootElement.GetProperty("status").GetString(), "Copy as cURL should mint Valid profile");
        }

        // 3c. Ingress mode accepts explicit loopback start and captures POST on 127.0.0.1
        using var startDoc = await PostWizardJsonAsync(http, $"{wizard.BaseUrl}/api/oauth/start", new { mode = "loopback" }).ConfigureAwait(false);
        AssertTrue(startDoc.RootElement.GetProperty("loopbackListening").GetBoolean(), "Ingress explicit loopback should listen on 127.0.0.1");
        string flowId = startDoc.RootElement.GetProperty("flowId").GetString()!;

        using var post3 = new FormUrlEncodedContent(new Dictionary<string, string>
        {
            ["code"] = "{\"access_token\":\"INGRESS_LOOP_TOK\",\"userId\":\"uid_ing\",\"inputEmailID\":\"ing%40example.com\"}"
        });
        using (HttpResponseMessage cbResp = await http.PostAsync($"http://127.0.0.1:{ingressOAuthPort}/signin/callback", post3).ConfigureAwait(false))
        {
            AssertEqual(HttpStatusCode.OK, cbResp.StatusCode, "Ingress loopback POST callback status");
        }

        string statusJson = string.Empty;
        for (int i = 0; i < 40; i++)
        {
            statusJson = await http.GetStringAsync($"{wizard.BaseUrl}/api/oauth/status?flowId={flowId}").ConfigureAwait(false);
            if (statusJson.Contains("\"captured\"", StringComparison.Ordinal)) break;
            await Task.Delay(50).ConfigureAwait(false);
        }
        AssertTrue(statusJson.Contains("\"captured\"", StringComparison.Ordinal), "Ingress loopback should capture token");
        AssertTrue(!statusJson.Contains("INGRESS_LOOP_TOK", StringComparison.Ordinal), "Ingress status must never leak token");

        // 3d. Ingress mode falls back to manual_ready cleanly when loopback port is busy
        using var blocker = new TcpListener(IPAddress.Loopback, ingressOAuthPort);
        blocker.Start();
        try
        {
            using var busyDoc = await PostWizardJsonAsync(http, $"{wizard.BaseUrl}/api/oauth/start", new { mode = "loopback" }).ConfigureAwait(false);
            AssertEqual("manual_ready", busyDoc.RootElement.GetProperty("state").GetString(), "Busy port in Ingress should fall back to manual_ready");
            AssertTrue(!busyDoc.RootElement.GetProperty("loopbackListening").GetBoolean(), "Busy port should report loopbackListening=false");
        }
        finally
        {
            blocker.Stop();
        }
    }

    private static async Task TestInstallDiagnosticsAndLivenessAsync()
    {
        using var env = new TempTestDir();
        await using var cert = new MockSamsungCertServer();
        string data = Path.Combine(env.Dir, "data");
        await ProvisionProfileAsync(data, "default", "DUID_DIAG_55", cert).ConfigureAwait(false);
        string tpkPath = Path.Combine(env.Dir, "HeraldReceiver-0.5.0-tizen40-unsigned.tpk");
        CreateSyntheticHeraldTpk(tpkPath, apiVersion: "4.0");

        int closedHeraldPort;
        using (var tmp = new TcpListener(IPAddress.Loopback, 0))
        {
            tmp.Start();
            closedHeraldPort = ((IPEndPoint)tmp.LocalEndpoint).Port;
        }

        // 1. Foreground install where :7979 refuses -> performs one active liveness recheck and detects pid_changed.
        int executeCalls = 0;
        await using (var sdb = new MockSdbdServer())
        {
            sdb.Capabilities["duid"] = "DUID_DIAG_55";
            sdb.Capabilities["platform_version"] = "5.5";
            sdb.Capabilities["model_name"] = "QE65TEST00";
            sdb.Capabilities["cpu_arch"] = "armv7";
            sdb.Capabilities["appid2pid_support"] = "enabled";
            sdb.CustomShellHandler = cmd =>
            {
                if (cmd.StartsWith("0 vd_appinstall ", StringComparison.Ordinal))
                    return "was_install_app return WAS_TRUE\napp_id[co.tbrkr.herald] install completed\ncmd_ret:0\n";
                if (cmd == "0 execute co.tbrkr.herald.tv")
                {
                    int n = Interlocked.Increment(ref executeCalls);
                    return n == 1
                        ? "... successfully launched pid = 1234 with debug 0\n"
                        : "... successfully launched pid = 1280 with debug 0\n";
                }
                if (cmd.StartsWith("0 rmfile ", StringComparison.Ordinal))
                    return "rmfile ok\n";
                return "closed\n";
            };

            var workflow = new InstallerWorkflow(new CertificateProfileStore(data));
            InstallResult res = await workflow.RunInstallAsync(new InstallOptions
            {
                TvIp = "127.0.0.1",
                LocalTpkPath = tpkPath,
                SdbPort = sdb.Port,
                HeraldPort = closedHeraldPort,
                HeraldProbeTimeout = TimeSpan.FromMilliseconds(400),
                HeraldProbePollInterval = TimeSpan.FromMilliseconds(150)
            }).ConfigureAwait(false);

            AssertTrue(res.Success && res.PackageInstalled, "Install itself succeeded");
            AssertTrue(res.HeraldInfo is null, "Herald did not answer on closed port");
            AssertEqual(2, executeCalls, "Expected initial execute plus one bounded liveness execute");
            AssertTrue(res.Diagnostics is not null, "Diagnostics should be populated");
            AssertEqual("5.5", res.Diagnostics!.Platform, "Platform");
            AssertEqual("QE65TEST00", res.Diagnostics.Model, "Model");
            AssertEqual("armv7", res.Diagnostics.Arch, "Arch");
            AssertEqual("0.5.0", res.Diagnostics.PackageVersion, "PackageVersion");
            AssertEqual("4.0", res.Diagnostics.PackageApiVersion, "PackageApiVersion");
            AssertEqual(1234, res.Diagnostics.LaunchPid, "LaunchPid");
            AssertEqual(1280, res.Diagnostics.RecheckPid, "RecheckPid");
            AssertEqual(HeraldProbeOutcome.ConnectionRefused, res.Diagnostics.Probe, "Probe outcome");
            AssertEqual(InstallDiagnostics.LivenessPidChanged, res.Diagnostics.Liveness, "Liveness pid_changed");
            AssertEqual(InstallDiagnostics.LivenessMethodExecute, res.Diagnostics.LivenessMethod, "Liveness method execute");
            AssertTrue(res.Diagnostics.Summary.Contains("T5.5 QE65TEST00 armv7", StringComparison.Ordinal), $"Summary TV block: {res.Diagnostics.Summary}");
            AssertTrue(res.Diagnostics.Summary.Contains("PID 1234>1280", StringComparison.Ordinal), $"Summary PID delta: {res.Diagnostics.Summary}");
            AssertTrue(res.Diagnostics.Summary.Contains("7979 refused", StringComparison.Ordinal), $"Summary probe: {res.Diagnostics.Summary}");
            AssertTrue(res.Diagnostics.Summary.Contains("pid_changed", StringComparison.Ordinal), $"Summary liveness: {res.Diagnostics.Summary}");
            AssertTrue(!res.Diagnostics.Summary.Contains("127.0.0.1", StringComparison.Ordinal), "Summary must not include IP");
            AssertTrue(!res.Diagnostics.Summary.Contains("DUID_DIAG_55", StringComparison.Ordinal), "Summary must not include DUID");
        }

        // 2. Same PID on recheck -> same_pid; --no-launch must NEVER call 0 execute; tight deadline never misclassifies refused as timeout.
        int samePidCalls = 0;
        await using (var sdb2 = new MockSdbdServer())
        {
            sdb2.Capabilities["duid"] = "DUID_DIAG_55";
            sdb2.Capabilities["platform_version"] = "5.5";
            sdb2.Capabilities["model_name"] = "Living Room TV"; // spaces -> rejected as user-assigned name
            sdb2.CustomShellHandler = cmd =>
            {
                if (cmd.StartsWith("0 vd_appinstall ", StringComparison.Ordinal))
                    return "was_install_app return WAS_TRUE\napp_id[co.tbrkr.herald] install completed\ncmd_ret:0\n";
                if (cmd == "0 execute co.tbrkr.herald.tv")
                {
                    Interlocked.Increment(ref samePidCalls);
                    return "... successfully launched pid = 5500 with debug 0\n";
                }
                if (cmd.StartsWith("0 rmfile ", StringComparison.Ordinal))
                    return "rmfile ok\n";
                return "closed\n";
            };

            var workflow = new InstallerWorkflow(new CertificateProfileStore(data));
            InstallResult sameRes = await workflow.RunInstallAsync(new InstallOptions
            {
                TvIp = "127.0.0.1",
                LocalTpkPath = tpkPath,
                SdbPort = sdb2.Port,
                HeraldPort = closedHeraldPort,
                HeraldProbeTimeout = TimeSpan.FromMilliseconds(520),
                HeraldProbePollInterval = TimeSpan.FromMilliseconds(250)
            }).ConfigureAwait(false);
            AssertEqual(InstallDiagnostics.LivenessSamePid, sameRes.Diagnostics!.Liveness, "Same PID must report same_pid");
            AssertEqual(HeraldProbeOutcome.ConnectionRefused, sameRes.Diagnostics.Probe, "Closed port near deadline must stay connection_refused");
            AssertTrue(sameRes.Diagnostics.Model is null && !sameRes.Diagnostics.Summary.Contains("Living Room", StringComparison.Ordinal),
                "Space-containing user TV names must be excluded from sanitized Model/Summary");

            int beforeNoLaunch = samePidCalls;
            InstallResult noLaunchRes = await workflow.RunInstallAsync(new InstallOptions
            {
                TvIp = "127.0.0.1",
                LocalTpkPath = tpkPath,
                SdbPort = sdb2.Port,
                HeraldPort = closedHeraldPort,
                NoLaunch = true,
                HeraldProbeTimeout = TimeSpan.Zero
            }).ConfigureAwait(false);
            AssertEqual(beforeNoLaunch, samePidCalls, "--no-launch must never execute app or run liveness execute");
            AssertEqual(InstallDiagnostics.LaunchSkipped, noLaunchRes.Diagnostics!.Launch, "LaunchSkipped");
            AssertEqual(InstallDiagnostics.LivenessSkipped, noLaunchRes.Diagnostics.Liveness, "LivenessSkipped");
            AssertEqual(HeraldProbeOutcome.Skipped, noLaunchRes.Diagnostics.Probe, "ProbeSkipped");
        }

        // 3. Initial launch rejection ([118,-11]) preserves PackageInstalled=true, reports BlockerLaunchRejected + Diagnostics,
        //    and never leaks raw SDB output or triggers a second execute.
        int rejectedExecCalls = 0;
        await using (var sdbReject = new MockSdbdServer())
        {
            sdbReject.Capabilities["duid"] = "DUID_DIAG_55";
            sdbReject.Capabilities["platform_version"] = "tizen_5.5";
            sdbReject.Capabilities["model_name"] = "DUID_DIAG_55"; // echoed DUID must be stripped
            sdbReject.Capabilities["cpu_arch"] = "armv7l";
            sdbReject.CustomShellHandler = cmd =>
            {
                if (cmd.StartsWith("0 vd_appinstall ", StringComparison.Ordinal))
                    return "was_install_app return WAS_TRUE\napp_id[co.tbrkr.herald] install completed\ncmd_ret:0\n";
                if (cmd == "0 execute co.tbrkr.herald.tv")
                {
                    Interlocked.Increment(ref rejectedExecCalls);
                    return "launched [118,-11] RAW_SDB_SECRET_DETAIL\n";
                }
                if (cmd.StartsWith("0 rmfile ", StringComparison.Ordinal))
                    return "rmfile ok\n";
                return "closed\n";
            };

            var workflow = new InstallerWorkflow(new CertificateProfileStore(data));
            InstallResult rejRes = await workflow.RunInstallAsync(new InstallOptions
            {
                TvIp = "127.0.0.1",
                LocalTpkPath = tpkPath,
                SdbPort = sdbReject.Port,
                HeraldPort = closedHeraldPort,
                HeraldProbeTimeout = TimeSpan.FromMilliseconds(400)
            }).ConfigureAwait(false);

            AssertTrue(!rejRes.Success, "Launch rejection should not report full live success");
            AssertTrue(rejRes.PackageInstalled, "PackageInstalled must remain true when launch is rejected");
            AssertEqual(InstallerWorkflow.BlockerLaunchRejected, rejRes.Blocker, "BlockerLaunchRejected");
            AssertEqual(1, rejectedExecCalls, "Launch rejection must not issue a second execute");
            AssertTrue(rejRes.SdbInstall is { Success: true }, "SdbInstall success preserved");
            AssertTrue(rejRes.Diagnostics is not null, "Diagnostics populated on launch rejection");
            AssertEqual(InstallDiagnostics.LaunchRejected, rejRes.Diagnostics!.Launch, "Launch diagnostics state");
            AssertEqual("5.5", rejRes.Diagnostics.Platform, "Normalized tizen_5.5 platform");
            AssertTrue(rejRes.Diagnostics.Model is null, "DUID echoed in model_name must be rejected");
            AssertTrue(!rejRes.Diagnostics.Summary.Contains("DUID_DIAG_55", StringComparison.Ordinal), "Summary excludes echoed DUID");
            AssertTrue(!(rejRes.Error ?? string.Empty).Contains("RAW_SDB_SECRET_DETAIL", StringComparison.Ordinal) &&
                       !(rejRes.Guidance ?? string.Empty).Contains("RAW_SDB_SECRET_DETAIL", StringComparison.Ordinal),
                "Launch rejection error/guidance must be sanitized");
        }

        // 4. Semantic diagnostics field sanitizer rejects identifying values and oversized inputs without truncating first.
        InstallDiagnostics dirty = InstallDiagnostics.Create(
            installerVersion: "192.0.2.10",
            platform: "192.0.2.10",
            model: "UN55ABCD1234",
            arch: "custom_secret_arch",
            packageVersion: "198.51.100.1",
            packageApiVersion: "203.0.113.5",
            releaseTag: "AA-BB-CC-DD-EE-FF",
            unsignedSha256: "abcdef01not64hex",
            launch: InstallDiagnostics.LaunchPidState,
            launchPid: 1234,
            recheckPid: null,
            probe: HeraldProbeOutcome.ConnectionRefused,
            firstProbe: null,
            httpStatus: null,
            attempts: 1,
            elapsedMs: 1000,
            liveness: InstallDiagnostics.LivenessSkipped,
            livenessMethod: InstallDiagnostics.LivenessMethodNone,
            runningVersion: "v192.0.2.99",
            excludeDuid: "UN55ABCD1234");
        AssertEqual("unknown", dirty.InstallerVersion, "IPv4 installer version rejected");
        AssertTrue(dirty.Platform is null, "IPv4 platform rejected");
        AssertTrue(dirty.Model is null, "Model matching DUID rejected");
        AssertTrue(dirty.Arch is null, "Unknown arch rejected");
        AssertTrue(dirty.PackageVersion is null, "IPv4 package version rejected");
        AssertTrue(dirty.PackageApiVersion is null, "IPv4 API version rejected");
        AssertTrue(dirty.ReleaseTag is null, "Hyphenated MAC tag rejected");
        AssertTrue(dirty.Artifact is null, "Non-64-hex artifact rejected");
        AssertTrue(dirty.RunningVersion is null, "v-prefixed IPv4 runningVersion rejected");

        foreach (string badModel in new[] { "Bedroom", "192.0.2.10", "AA-BB-CC-DD-EE-FF", "AA:BB:CC:DD:EE:FF", "SHCA2HLYZ4U7W", "UN55" + new string('A', 40) })
        {
            InstallDiagnostics m = InstallDiagnostics.Create(
                "0.1.8", "5.5", badModel, "armv7", "0.6.7", "4.0", "v0.15.4", null,
                InstallDiagnostics.LaunchPidState, 100, null, HeraldProbeOutcome.ConnectionRefused,
                null, null, 1, 500, InstallDiagnostics.LivenessSkipped, InstallDiagnostics.LivenessMethodNone, null);
            AssertTrue(m.Model is null, $"Non-hardware model '{badModel}' must be rejected");
        }

        // 4b. DUID-bearing prerelease version tags and oversized padded SHA inputs are rejected across all fields.
        InstallDiagnostics duidInVer = InstallDiagnostics.Create(
            installerVersion: "0.1.8-QE65TEST00",
            platform: "5.5",
            model: "QE65TEST00",
            arch: "armv7",
            packageVersion: "0.5.0-QE65TEST00",
            packageApiVersion: "4.0",
            releaseTag: "v0.15.4-QE65TEST00",
            unsignedSha256: new string(' ', 40) + new string('a', 64) + new string(' ', 40),
            launch: InstallDiagnostics.LaunchPidState,
            launchPid: 1234,
            recheckPid: null,
            probe: HeraldProbeOutcome.Ok,
            firstProbe: null,
            httpStatus: 200,
            attempts: 1,
            elapsedMs: 500,
            liveness: InstallDiagnostics.LivenessSkipped,
            livenessMethod: InstallDiagnostics.LivenessMethodNone,
            runningVersion: "0.5.0-QE65TEST00",
            excludeDuid: "QE65TEST00");
        AssertEqual("unknown", duidInVer.InstallerVersion, "Non-convention prerelease installerVersion rejected");
        AssertTrue(duidInVer.Model is null, "DUID model rejected");
        AssertTrue(duidInVer.PackageVersion is null, "DUID-bearing prerelease packageVersion rejected");
        AssertTrue(duidInVer.ReleaseTag is null, "DUID-bearing prerelease releaseTag rejected");
        AssertTrue(duidInVer.Artifact is null, "Oversized raw SHA-256 rejected before trim");
        AssertTrue(duidInVer.RunningVersion is null, "DUID-bearing runningVersion rejected");
        AssertTrue(!duidInVer.Summary.Contains("QE65TEST00", StringComparison.Ordinal), "DUID must never appear anywhere in summary");

        InstallDiagnostics validPre = InstallDiagnostics.Create(
            "0.1.8", "5.5", "QE65Q77TATXXC", "armv7", "0.6.7-rc.1", "4.0", "v0.15.4-rc.1", new string('b', 64),
            InstallDiagnostics.LaunchTimeout, null, null, HeraldProbeOutcome.Skipped,
            null, null, 0, 0, InstallDiagnostics.LivenessSkipped, InstallDiagnostics.LivenessMethodNone, "0.6.7-rc.1", "SHCA2HLYZ4U7W");
        AssertEqual("0.6.7-rc.1", validPre.PackageVersion, "Convention -rc.1 prerelease accepted");
        AssertEqual("v0.15.4-rc.1", validPre.ReleaseTag, "Convention tag -rc.1 accepted");
        AssertTrue(validPre.Summary.Contains("L:timeout | 7979 skipped", StringComparison.Ordinal), $"Timeout summary: {validPre.Summary}");

        // 4c. Numeric DUID matching PID and oversized whitespace-padded state fields are rejected.
        InstallDiagnostics numericDuid = InstallDiagnostics.Create(
            installerVersion: "0.1.8",
            platform: "5.5",
            model: null,
            arch: "armv7",
            packageVersion: "0.6.7",
            packageApiVersion: "4.0",
            releaseTag: null,
            unsignedSha256: null,
            launch: new string(' ', 50) + InstallDiagnostics.LaunchPidState,
            launchPid: 12345678,
            recheckPid: 12345678,
            probe: new string(' ', 50) + HeraldProbeOutcome.ConnectionRefused,
            firstProbe: new string(' ', 50) + HeraldProbeOutcome.Timeout,
            httpStatus: null,
            attempts: 1,
            elapsedMs: 500,
            liveness: new string(' ', 50) + InstallDiagnostics.LivenessSamePid,
            livenessMethod: new string(' ', 50) + InstallDiagnostics.LivenessMethodExecute,
            runningVersion: null,
            excludeDuid: "12345678");
        AssertTrue(numericDuid.LaunchPid is null && numericDuid.RecheckPid is null, "PID matching numeric DUID must be stripped");
        AssertTrue(!numericDuid.Summary.Contains("12345678", StringComparison.Ordinal), "Numeric DUID must not appear in summary");
        AssertEqual(InstallDiagnostics.LaunchUnknown, numericDuid.Launch, "Oversized padded launch falls back to unknown");
        AssertEqual(HeraldProbeOutcome.Unknown, numericDuid.Probe, "Oversized padded probe falls back to unknown");
        AssertEqual(InstallDiagnostics.LivenessUnknown, numericDuid.Liveness, "Oversized padded liveness falls back to unknown");
        AssertEqual(InstallDiagnostics.LivenessMethodNone, numericDuid.LivenessMethod, "Oversized padded livenessMethod falls back to none");

        // 5. AutomaticUpdates eligibility normalizes tizen_5.5 and tizen-5.5 consistently while rejecting prose and Tizen 3.0.
        var eligibleInfo = new HeraldReceiverInfo(
            App: "herald",
            Version: "0.6.7",
            Edition: "tizen",
            Api: 2,
            CertSha256: new string('a', 64),
            PinSha256: null,
            DeviceId: "dev-1",
            Name: "TV",
            Model: "QE65TEST00",
            PairingAllowed: true,
            CompanionV1: true,
            GroupedFingerprint: "AAAA AAAA AAAA AAAA");
        AssertTrue(AutomaticUpdates.Eligible(eligibleInfo, "5.5"), "5.5 eligible");
        AssertTrue(AutomaticUpdates.Eligible(eligibleInfo, "tizen_5.5"), "tizen_5.5 eligible");
        AssertTrue(AutomaticUpdates.Eligible(eligibleInfo, "tizen-5.5"), "tizen-5.5 eligible");
        AssertTrue(!AutomaticUpdates.Eligible(eligibleInfo, "tizen_3.0"), "tizen_3.0 ineligible");
        AssertTrue(!AutomaticUpdates.Eligible(eligibleInfo, "Tizen 5.5"), "prose Tizen 5.5 ineligible");
        AssertTrue(!AutomaticUpdates.Eligible(eligibleInfo, "5.5 not supported"), "numeric-leading prose ineligible");
        AssertTrue(!AutomaticUpdates.Eligible(eligibleInfo, "tizen-5.5 invalid version"), "prefixed trailing prose ineligible");

        // 5b. Initial execute timeout preserves PackageInstalled=true, reports BlockerLaunchRejected + L:timeout,
        //     and explicit opt-out / local TPK still removes existing auto-update subscriptions on LaunchRejected.
        await using (var sdbTimeout = new MockSdbdServer())
        {
            sdbTimeout.Capabilities["duid"] = "DUID_DIAG_55";
            sdbTimeout.Capabilities["platform_version"] = "5.5";
            sdbTimeout.CustomShellHandler = cmd =>
            {
                if (cmd.StartsWith("0 vd_appinstall ", StringComparison.Ordinal))
                    return "was_install_app return WAS_TRUE\napp_id[co.tbrkr.herald] install completed\ncmd_ret:0\n";
                if (cmd == "0 execute co.tbrkr.herald.tv")
                {
                    Thread.Sleep(900);
                    return "successfully launched pid = 7777\n";
                }
                if (cmd.StartsWith("0 rmfile ", StringComparison.Ordinal))
                    return "rmfile ok\n";
                return "closed\n";
            };
            var wfTimeout = new InstallerWorkflow(new CertificateProfileStore(data));
            InstallResult timeoutRes = await wfTimeout.RunInstallAsync(new InstallOptions
            {
                TvIp = "127.0.0.1",
                LocalTpkPath = tpkPath,
                SdbPort = sdbTimeout.Port,
                HeraldPort = closedHeraldPort,
                SdbControlTimeout = TimeSpan.FromMilliseconds(350),
                HeraldProbeTimeout = TimeSpan.FromMilliseconds(300)
            }).ConfigureAwait(false);
            AssertTrue(!timeoutRes.Success && timeoutRes.PackageInstalled, "Launch timeout preserves PackageInstalled=true");
            AssertEqual(InstallerWorkflow.BlockerLaunchRejected, timeoutRes.Blocker, "Launch timeout blocker");
            AssertEqual(InstallDiagnostics.LaunchTimeout, timeoutRes.Diagnostics!.Launch, "Launch timeout diagnostics state");
            AssertTrue(timeoutRes.Diagnostics.Summary.Contains("L:timeout | 7979 skipped", StringComparison.Ordinal), timeoutRes.Diagnostics.Summary);
        }

        // 5c. Active diagnostic recheck is bounded at <= 3s even when SdbControlTimeout == TimeSpan.Zero.
        int stallExecCalls = 0;
        await using (var sdbRecheckStall = new MockSdbdServer())
        {
            sdbRecheckStall.Capabilities["duid"] = "DUID_DIAG_55";
            sdbRecheckStall.Capabilities["platform_version"] = "5.5";
            sdbRecheckStall.CustomShellHandler = cmd =>
            {
                if (cmd.StartsWith("0 vd_appinstall ", StringComparison.Ordinal))
                    return "was_install_app return WAS_TRUE\napp_id[co.tbrkr.herald] install completed\ncmd_ret:0\n";
                if (cmd == "0 execute co.tbrkr.herald.tv")
                {
                    int n = Interlocked.Increment(ref stallExecCalls);
                    if (n == 1) return "... successfully launched pid = 6100 with debug 0\n";
                    Thread.Sleep(5000);
                    return "... successfully launched pid = 6101 with debug 0\n";
                }
                if (cmd.StartsWith("0 rmfile ", StringComparison.Ordinal))
                    return "rmfile ok\n";
                return "closed\n";
            };
            var wfBounded = new InstallerWorkflow(new CertificateProfileStore(data));
            var swBounded = System.Diagnostics.Stopwatch.StartNew();
            using var outerTimeout = new CancellationTokenSource(TimeSpan.FromSeconds(8));
            InstallResult boundedRes = await wfBounded.RunInstallAsync(new InstallOptions
            {
                TvIp = "127.0.0.1",
                LocalTpkPath = tpkPath,
                SdbPort = sdbRecheckStall.Port,
                HeraldPort = closedHeraldPort,
                SdbControlTimeout = TimeSpan.Zero,
                HeraldProbeTimeout = TimeSpan.FromMilliseconds(300)
            }, ct: outerTimeout.Token).ConfigureAwait(false);
            swBounded.Stop();
            AssertTrue(boundedRes.Success && boundedRes.PackageInstalled, "Stalled active recheck must not fail install");
            AssertTrue(!outerTimeout.IsCancellationRequested && swBounded.Elapsed < TimeSpan.FromSeconds(6),
                $"Active diagnostic recheck with SdbControlTimeout=0 must stay bounded (~3s), elapsed={swBounded.ElapsedMilliseconds}ms");
        }

        // 5d. Explicit autoUpdates=false opt-out is honored when PackageInstalled=true and launch is rejected.
        {
            string optData = Path.Combine(env.Dir, "optout-launch-reject");
            await ProvisionProfileAsync(optData, "default", "DUID_DIAG_55", cert).ConfigureAwait(false);
            await using var heraldLive = new MockHeraldHttpsServer("0.4.2");
            await using var sdbOpt = new MockSdbdServer();
            sdbOpt.Capabilities["duid"] = "DUID_DIAG_55";
            sdbOpt.Capabilities["platform_version"] = "5.5";
            sdbOpt.CustomShellHandler = cmd =>
            {
                if (cmd.StartsWith("0 vd_appinstall ", StringComparison.Ordinal))
                    return "was_install_app return WAS_TRUE\napp_id[co.tbrkr.herald] install completed\ncmd_ret:0\n";
                if (cmd == "0 execute co.tbrkr.herald.tv")
                    return "launched [118,-11]\n";
                if (cmd.StartsWith("0 rmfile ", StringComparison.Ordinal))
                    return "rmfile ok\n";
                return "closed\n";
            };
            await using var optWizard = new WebWizardServer(new WebWizardOptions
            {
                BindAddress = "127.0.0.1",
                Port = 0,
                DataDir = optData,
                DefaultSdbPort = sdbOpt.Port,
                DefaultHeraldPort = heraldLive.Port,
                HeraldProbeTimeout = TimeSpan.FromMilliseconds(300)
            });
            optWizard.Start();
            await optWizard.Updates.ConfigureAsync("127.0.0.1", "default", enabled: true, CancellationToken.None).ConfigureAwait(false);
            AssertEqual(1, optWizard.Updates.List().Length, "TV enrolled prior to opt-out install");

            var rejectedOptOutResult = new InstallResult
            {
                Success = false,
                PackageInstalled = true,
                Blocker = InstallerWorkflow.BlockerLaunchRejected,
                TvIp = "127.0.0.1",
                Duid = "DUID_DIAG_55",
                PackageId = CliCommandRouter.DefaultPackageId,
                AppId = CliCommandRouter.DefaultAppId,
                PackageVersion = "0.5.0"
            };
            string afterOptOut = optWizard.Updates.AfterInstall(new InstallOptions
            {
                TvIp = "127.0.0.1",
                ProfileName = "default",
                SdbPort = sdbOpt.Port,
                HeraldPort = heraldLive.Port
            }, rejectedOptOutResult, autoUpdates: false);
            AssertEqual("off", afterOptOut, "Explicit autoUpdates=false on LaunchRejected must opt out");
            AssertEqual(0, optWizard.Updates.List().Length, "Active subscription removed on LaunchRejected opt-out");
            AssertEqual(1, optWizard.Updates.DisabledTvs().Length, "Disabled opt-out persisted on LaunchRejected");
        }

        // 6. Invalid ports (0, negative, overflow, float, string, null) are rejected up front with HTTP 400.
        var workflowPortCheck = new InstallerWorkflow(new CertificateProfileStore(data));
        bool threwPort = false;
        try
        {
            _ = await workflowPortCheck.RunInstallAsync(new InstallOptions
            {
                TvIp = "127.0.0.1",
                LocalTpkPath = tpkPath,
                HeraldPort = 0
            }).ConfigureAwait(false);
        }
        catch (ArgumentOutOfRangeException)
        {
            threwPort = true;
        }
        AssertTrue(threwPort, "InstallerWorkflow must reject HeraldPort=0 before starting");

        await using (var wizard = new WebWizardServer(new WebWizardOptions
        {
            BindAddress = "127.0.0.1",
            Port = 0,
            DataDir = Path.Combine(env.Dir, "wiz-port"),
            HeraldProbeTimeout = TimeSpan.Zero
        }))
        {
            wizard.Start();
            using var http = new HttpClient();
            string[] badPortBodies =
            {
                "{\"tvIp\":\"127.0.0.1\",\"heraldPort\":0}",
                "{\"tvIp\":\"127.0.0.1\",\"heraldPort\":2147483648}",
                "{\"tvIp\":\"127.0.0.1\",\"heraldPort\":0.5}",
                "{\"tvIp\":\"127.0.0.1\",\"heraldPort\":0.0}",
                "{\"tvIp\":\"127.0.0.1\",\"heraldPort\":\"0\"}",
                "{\"tvIp\":\"127.0.0.1\",\"heraldPort\":null}",
                "{\"tvIp\":\"127.0.0.1\",\"heraldPort\":0,\"heraldPort\":7979}"
            };
            foreach (string rawJson in badPortBodies)
            {
                using var badPortReq = new HttpRequestMessage(HttpMethod.Post, $"{wizard.BaseUrl}/api/install")
                {
                    Content = new StringContent(rawJson, Encoding.UTF8, "application/json")
                };
                badPortReq.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
                using HttpResponseMessage badPortResp = await http.SendAsync(badPortReq).ConfigureAwait(false);
                AssertEqual(HttpStatusCode.BadRequest, badPortResp.StatusCode, $"WebWizardServer must reject {rawJson} with HTTP 400");
            }

            // Conflicting JSON body port + query port returns HTTP 400.
            using (var conflictReq = new HttpRequestMessage(HttpMethod.Post, $"{wizard.BaseUrl}/api/install?heraldPort=0")
            {
                Content = new StringContent("{\"tvIp\":\"127.0.0.1\",\"heraldPort\":7979}", Encoding.UTF8, "application/json")
            })
            {
                conflictReq.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
                using HttpResponseMessage conflictResp = await http.SendAsync(conflictReq).ConfigureAwait(false);
                AssertEqual(HttpStatusCode.BadRequest, conflictResp.StatusCode, "JSON + query heraldPort conflict must return HTTP 400");
            }

            // Duplicate multipart heraldPort field returns HTTP 400.
            using (var mpContent = new MultipartFormDataContent("----HeraldDupPortTest"))
            {
                mpContent.Add(new StringContent("127.0.0.1"), "tvIp");
                mpContent.Add(new StringContent("0"), "heraldPort");
                mpContent.Add(new StringContent("7979"), "heraldPort");
                mpContent.Add(new ByteArrayContent(new byte[] { 1, 2, 3, 4 }), "file", "test.tpk");
                using var mpReq = new HttpRequestMessage(HttpMethod.Post, $"{wizard.BaseUrl}/api/install") { Content = mpContent };
                mpReq.Headers.Add(WebWizardServer.WizardCsrfHeader, "1");
                using HttpResponseMessage mpResp = await http.SendAsync(mpReq).ConfigureAwait(false);
                AssertEqual(HttpStatusCode.BadRequest, mpResp.StatusCode, "Duplicate multipart heraldPort must return HTTP 400");
            }
        }
    }

    private static void AssertTrue(bool condition, string message)
    {
        if (!condition)
            throw new InvalidOperationException($"Assertion failed: {message}");
    }

    private static void AssertEqual<T>(T expected, T actual, string label)
    {
        if (!EqualityComparer<T>.Default.Equals(expected, actual))
            throw new InvalidOperationException($"Assertion failed ({label}): expected '{expected}', got '{actual}'.");
    }

    private sealed class TempTestDir : IDisposable
    {
        public string Dir { get; }

        public TempTestDir()
        {
            Dir = Path.Combine(Path.GetTempPath(), $"herald-app-tests-{Guid.NewGuid():N}");
            Directory.CreateDirectory(Dir);
        }

        public void Dispose()
        {
            try
            {
                if (Directory.Exists(Dir))
                    Directory.Delete(Dir, recursive: true);
            }
            catch
            {
            }
        }
    }

    private sealed class MockTvRestServer : IAsyncDisposable
    {
        private readonly HttpListener _listener = new();
        private readonly CancellationTokenSource _cts = new();
        private readonly Task _loop;
        private readonly string _payloadJson;

        public int Port { get; }

        public MockTvRestServer(string modelName, string developerMode, string developerIp)
        {
            Port = MockSamsungCertServer.AllocateFreePort();
            _payloadJson = JsonSerializer.Serialize(new
            {
                device = new
                {
                    name = $"[TV] {modelName}",
                    modelName,
                    OS = "Tizen",
                    developerMode,
                    developerIP = developerIp,
                    PowerState = "on",
                    id = "uuid:mock-tv-1"
                }
            });

            _listener.Prefixes.Add($"http://127.0.0.1:{Port}/");
            _listener.Start();
            _loop = Task.Run(ServeAsync);
        }

        private async Task ServeAsync()
        {
            while (!_cts.IsCancellationRequested)
            {
                HttpListenerContext ctx;
                try { ctx = await _listener.GetContextAsync().ConfigureAwait(false); }
                catch { break; }

                byte[] bytes = Encoding.UTF8.GetBytes(_payloadJson);
                ctx.Response.StatusCode = 200;
                ctx.Response.ContentType = "application/json";
                ctx.Response.ContentLength64 = bytes.Length;
                await ctx.Response.OutputStream.WriteAsync(bytes).ConfigureAwait(false);
                ctx.Response.Close();
            }
        }

        public async ValueTask DisposeAsync()
        {
            _cts.Cancel();
            try { _listener.Stop(); _listener.Close(); } catch { }
            try { await _loop.WaitAsync(TimeSpan.FromSeconds(1)).ConfigureAwait(false); } catch { }
            _cts.Dispose();
        }
    }

    private sealed class MockHeraldHttpsServer : IAsyncDisposable
    {
        private readonly TcpListener _listener;
        private readonly CancellationTokenSource _cts = new();
        private readonly Task _loop;
        private readonly X509Certificate2 _cert;
        private readonly string _bodyJson;
        /// <summary>One answer for each question, the last one stays. Null leaves the field out, like an older receiver.</summary>
        public ConcurrentQueue<bool?> Busy { get; } = new();

        public int Port { get; }
        public string CertSha256Hex { get; }

        public MockHeraldHttpsServer(string version)
        {
            using var rsa = RSA.Create(2048);
            var req = new CertificateRequest("CN=HeraldMockTV", rsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
            using var ephemeral = req.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddDays(30));
            byte[] pfx = ephemeral.Export(X509ContentType.Pfx);
            _cert = new X509Certificate2(pfx, (string?)null, X509KeyStorageFlags.Exportable);
            CertSha256Hex = Convert.ToHexString(SHA256.HashData(_cert.RawData)).ToLowerInvariant();

            _bodyJson = JsonSerializer.Serialize(new
            {
                app = "herald",
                version,
                edition = "tizen",
                api = 1,
                cert_sha256 = CertSha256Hex,
                id = "herald-mock-tv",
                name = "Living Room TV",
                model = "QN65TEST",
                pairing = true,
                companion_v1 = true
            });

            _listener = new TcpListener(IPAddress.Loopback, 0);
            _listener.Start();
            Port = ((IPEndPoint)_listener.LocalEndpoint).Port;
            _loop = Task.Run(AcceptLoopAsync);
        }

        private async Task AcceptLoopAsync()
        {
            while (!_cts.IsCancellationRequested)
            {
                TcpClient client;
                try { client = await _listener.AcceptTcpClientAsync(_cts.Token).ConfigureAwait(false); }
                catch { break; }

                _ = Task.Run(async () =>
                {
                    using var ownedClient = client;
                    await using var ssl = new SslStream(ownedClient.GetStream(), leaveInnerStreamOpen: false);
                    try
                    {
                        await ssl.AuthenticateAsServerAsync(_cert, false, SslProtocols.Tls12 | SslProtocols.Tls13, false).ConfigureAwait(false);
                        byte[] buf = new byte[2048];
                        _ = await ssl.ReadAsync(buf, _cts.Token).ConfigureAwait(false);
                        bool? busy = null;
                        if (!(Busy.Count > 1 ? Busy.TryDequeue(out busy) : Busy.TryPeek(out busy))) busy = null;
                        string body = busy is { } shows
                            ? _bodyJson[..^1] + (shows ? ",\"busy\":true}" : ",\"busy\":false}") : _bodyJson;
                        byte[] payload = Encoding.UTF8.GetBytes(body);
                        string header = $"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {payload.Length}\r\nConnection: close\r\n\r\n";
                        await ssl.WriteAsync(Encoding.ASCII.GetBytes(header)).ConfigureAwait(false);
                        await ssl.WriteAsync(payload).ConfigureAwait(false);
                        await ssl.FlushAsync().ConfigureAwait(false);
                    }
                    catch
                    {
                    }
                });
            }
        }

        public async ValueTask DisposeAsync()
        {
            _cts.Cancel();
            try { _listener.Stop(); } catch { }
            try { await _loop.WaitAsync(TimeSpan.FromSeconds(1)).ConfigureAwait(false); } catch { }
            _cert.Dispose();
            _cts.Dispose();
        }
    }

    private static async Task TestDualReleaseAutoSelectionAsync()
    {
        using var env = new TempTestDir();
        await using var sdbd = new MockSdbdServer();
        await using var certServer = new MockSamsungCertServer();

        string tpk90Path = Path.Combine(env.Dir, "HeraldReceiver-0.3.0-unsigned.tpk");
        string tpk40Path = Path.Combine(env.Dir, "HeraldReceiver-0.3.0-tizen40-unsigned.tpk");
        CreateSyntheticHeraldTpk(tpk90Path, apiVersion: "9.0");
        CreateSyntheticHeraldTpk(tpk40Path, apiVersion: "4.0");
        byte[] bytes90 = File.ReadAllBytes(tpk90Path);
        byte[] bytes40 = File.ReadAllBytes(tpk40Path);
        string sha90 = Convert.ToHexString(SHA256.HashData(bytes90)).ToLowerInvariant();
        string sha40 = Convert.ToHexString(SHA256.HashData(bytes40)).ToLowerInvariant();

        int port = MockSamsungCertServer.AllocateFreePort();
        string baseUrl = $"http://127.0.0.1:{port}";
        using var listener = new HttpListener();
        listener.Prefixes.Add($"{baseUrl}/");
        listener.Start();
        using var cts = new CancellationTokenSource();
        Task serverTask = Task.Run(async () =>
        {
            while (!cts.IsCancellationRequested)
            {
                HttpListenerContext ctx;
                try { ctx = await listener.GetContextAsync().ConfigureAwait(false); }
                catch { break; }
                string p = ctx.Request.Url?.AbsolutePath ?? "/";
                byte[] body;
                string ct = "application/octet-stream";
                if (p.EndsWith("/releases", StringComparison.Ordinal))
                {
                    ct = "application/json";
                    body = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(new[]
                    {
                        new
                        {
                            tag_name = "v0.3.0-tizen",
                            name = "Herald 0.3.0",
                            draft = false,
                            prerelease = false,
                            published_at = "2026-12-18T00:00:00Z",
                            assets = new[]
                            {
                                new { name = "HeraldReceiver-0.3.0-unsigned.tpk", size = bytes90.Length, browser_download_url = $"{baseUrl}/dl/HeraldReceiver-0.3.0-unsigned.tpk" },
                                new { name = "HeraldReceiver-0.3.0-unsigned.tpk.sha256", size = 100, browser_download_url = $"{baseUrl}/dl/HeraldReceiver-0.3.0-unsigned.tpk.sha256" },
                                new { name = "HeraldReceiver-0.3.0-tizen40-unsigned.tpk", size = bytes40.Length, browser_download_url = $"{baseUrl}/dl/HeraldReceiver-0.3.0-tizen40-unsigned.tpk" },
                                new { name = "HeraldReceiver-0.3.0-tizen40-unsigned.tpk.sha256", size = 100, browser_download_url = $"{baseUrl}/dl/HeraldReceiver-0.3.0-tizen40-unsigned.tpk.sha256" }
                            }
                        }
                    }));
                }
                else if (p.EndsWith("tizen40-unsigned.tpk", StringComparison.Ordinal)) body = bytes40;
                else if (p.EndsWith("tizen40-unsigned.tpk.sha256", StringComparison.Ordinal)) { ct = "text/plain"; body = Encoding.UTF8.GetBytes($"{sha40}  HeraldReceiver-0.3.0-tizen40-unsigned.tpk\n"); }
                else if (p.EndsWith("-unsigned.tpk", StringComparison.Ordinal)) body = bytes90;
                else { ct = "text/plain"; body = Encoding.UTF8.GetBytes($"{sha90}  HeraldReceiver-0.3.0-unsigned.tpk\n"); }
                ctx.Response.StatusCode = 200;
                ctx.Response.ContentType = ct;
                ctx.Response.ContentLength64 = body.Length;
                await ctx.Response.OutputStream.WriteAsync(body).ConfigureAwait(false);
                ctx.Response.Close();
            }
        });

        try
        {
            string dataDir = Path.Combine(env.Dir, "data");
            await ProvisionProfileAsync(dataDir, "default", "TESTDUID0001", certServer).ConfigureAwait(false);
            var store = new CertificateProfileStore(dataDir);
            var workflow = new InstallerWorkflow(
                store,
                releaseClientFactory: () => new HeraldReleaseClient(apiBaseUrl: baseUrl, allowLoopbackHttp: true));

            // 1. Tizen 4.0 TV -> auto-selects api-version="4.0" TPK and uploads device-profile.xml
            sdbd.Capabilities["platform_version"] = "4.0";
            InstallResult res40 = await workflow.RunInstallAsync(new InstallOptions
            {
                TvIp = "127.0.0.1",
                SdbPort = sdbd.Port,
                NoLaunch = true,
                HeraldProbeTimeout = TimeSpan.Zero
            }).ConfigureAwait(false);
            AssertTrue(res40.Success, $"Tizen 4.0 dual-release install should succeed (err={res40.Error})");
            AssertEqual("4.0", res40.PackageApiVersion, "Auto-selected api-version=4.0 TPK");
            AssertTrue(sdbd.PushedFiles.Keys.Any(k => k.EndsWith("/device-profile.xml", StringComparison.Ordinal)),
                "Tizen 4.0 install must push device-profile.xml");

            // 2. Tizen 9.0 TV -> auto-selects api-version="9.0" TPK without pushing device-profile.xml
            sdbd.PushedFiles.Clear();
            sdbd.Capabilities["platform_version"] = "9.0";
            InstallResult res90 = await workflow.RunInstallAsync(new InstallOptions
            {
                TvIp = "127.0.0.1",
                SdbPort = sdbd.Port,
                NoLaunch = true,
                HeraldProbeTimeout = TimeSpan.Zero
            }).ConfigureAwait(false);
            AssertTrue(res90.Success, $"Tizen 9.0 dual-release install should succeed (err={res90.Error})");
            AssertEqual("9.0", res90.PackageApiVersion, "Auto-selected api-version=9.0 TPK");
            AssertTrue(!sdbd.PushedFiles.Keys.Any(k => k.EndsWith("/device-profile.xml", StringComparison.Ordinal)),
                "Tizen 9.0 install must not push device-profile.xml");
        }
        finally
        {
            cts.Cancel();
            try { listener.Stop(); listener.Close(); } catch { }
            try { await serverTask.WaitAsync(TimeSpan.FromSeconds(1)).ConfigureAwait(false); } catch { }
        }
    }

    private sealed class MockGitHubReleaseServer : IAsyncDisposable
    {
        private readonly HttpListener _listener = new();
        private readonly CancellationTokenSource _cts = new();
        private readonly Task _loop;
        private readonly string _tag;
        private readonly string _assetName;
        private readonly byte[] _tpkBytes;
        private readonly string _sha256Sidecar;

        public int Port { get; }
        public string BaseUrl => $"http://127.0.0.1:{Port}";

        public MockGitHubReleaseServer(string tag, string assetName, byte[] tpkBytes)
        {
            _tag = tag;
            _assetName = assetName;
            _tpkBytes = tpkBytes;
            string hex = Convert.ToHexString(SHA256.HashData(tpkBytes)).ToLowerInvariant();
            _sha256Sidecar = $"{hex}  {assetName}\n";

            Port = MockSamsungCertServer.AllocateFreePort();
            _listener.Prefixes.Add($"{BaseUrl}/");
            _listener.Start();
            _loop = Task.Run(ServeAsync);
        }

        private async Task ServeAsync()
        {
            while (!_cts.IsCancellationRequested)
            {
                HttpListenerContext ctx;
                try { ctx = await _listener.GetContextAsync().ConfigureAwait(false); }
                catch { break; }

                string path = ctx.Request.Url?.AbsolutePath ?? "/";
                byte[] body;
                string contentType;
                if (path.EndsWith("/releases", StringComparison.Ordinal))
                {
                    string json = JsonSerializer.Serialize(new[]
                    {
                        new
                        {
                            tag_name = _tag,
                            name = $"Herald {_tag}",
                            draft = false,
                            prerelease = _tag.Contains('-'),
                            published_at = "2026-12-17T00:00:00Z",
                            assets = new[]
                            {
                                new
                                {
                                    name = _assetName,
                                    size = _tpkBytes.Length,
                                    browser_download_url = $"{BaseUrl}/download/{_assetName}"
                                },
                                new
                                {
                                    name = $"{_assetName}.sha256",
                                    size = _sha256Sidecar.Length,
                                    browser_download_url = $"{BaseUrl}/download/{_assetName}.sha256"
                                }
                            }
                        }
                    });
                    body = Encoding.UTF8.GetBytes(json);
                    contentType = "application/json";
                }
                else if (path.EndsWith(".sha256", StringComparison.Ordinal))
                {
                    body = Encoding.UTF8.GetBytes(_sha256Sidecar);
                    contentType = "text/plain";
                }
                else
                {
                    body = _tpkBytes;
                    contentType = "application/octet-stream";
                }

                ctx.Response.StatusCode = 200;
                ctx.Response.ContentType = contentType;
                ctx.Response.ContentLength64 = body.Length;
                await ctx.Response.OutputStream.WriteAsync(body).ConfigureAwait(false);
                ctx.Response.Close();
            }
        }

        public async ValueTask DisposeAsync()
        {
            _cts.Cancel();
            try { _listener.Stop(); _listener.Close(); } catch { }
            try { await _loop.WaitAsync(TimeSpan.FromSeconds(1)).ConfigureAwait(false); } catch { }
            _cts.Dispose();
        }
    }
}
