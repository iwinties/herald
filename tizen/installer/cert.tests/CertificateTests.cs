using System.Formats.Asn1;
using System.IO.Compression;
using System.Net;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;

namespace Herald.TizenInstaller.Cert.Tests;

public static class CertificateTests
{
    public static async Task<int> RunAllAsync()
    {
        var tests = new (string Name, Func<Task> Run)[]
        {
            ("PinnedEndpointsAndAuthorizeUrl", TestPinnedEndpointsAndAuthorizeUrlAsync),
            ("OAuthCallbackAllFourFormatsAndErrors", TestOAuthCallbackAllFourFormatsAndErrorsAsync),
            ("OAuthProfileEmailFallback", TestOAuthProfileEmailFallbackAsync),
            ("OAuthLoopbackGetAndPostCapture", TestOAuthLoopbackGetAndPostCaptureAsync),
            ("CaStoreNestedZipDownloadCacheAndHttpsGuard", TestCaStoreNestedZipDownloadCacheAndHttpsGuardAsync),
            ("CaStorePrefersBinaryCertAddonOverStrayOne", TestCaStorePrefersBinaryCertAddonAsync),
            ("ValidateDuidsBoundsAndDedupe", TestValidateDuidsBoundsAndDedupeAsync),
            ("CsrGenerationAndUppercaseUrnAsn1San", TestCsrGenerationAndUppercaseUrnAsn1SanAsync),
            ("RemoteCertRequestPkcs12ChainAndErrors", TestRemoteCertRequestPkcs12ChainAndErrorsAsync),
            ("ProfileStoreProvisionExpandReuseAuthorAndNoTokenLeak", TestProfileStoreProvisionExpandReuseAuthorAndNoTokenLeakAsync),
            ("ProfileStoreEvaluateStatusAndNameValidation", TestProfileStoreEvaluateStatusAndNameValidationAsync),
            ("ProfileStoreBackupExportImportAndZipSlipRejection", TestProfileStoreBackupExportImportAndZipSlipRejectionAsync),
            ("ReviewRegressions_AuthorPreservationConcurrencyBackupRolesAndOAuth", TestReviewRegressionsAsync),
        };

        var passed = 0;
        var failed = 0;

        foreach (var (name, run) in tests)
        {
            try
            {
                await run().ConfigureAwait(false);
                Console.WriteLine($"PASS {name}");
                passed++;
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine($"FAIL {name}: {ex}");
                failed++;
            }
        }

        Console.WriteLine($"Summary: {passed} passed, {failed} failed ({tests.Length} total).");
        return failed == 0 ? 0 : 1;
    }

    private static Task TestPinnedEndpointsAndAuthorizeUrlAsync()
    {
        var defaults = SamsungCertEndpoints.Default;
        AssertEqual("v285zxnl3h", defaults.OAuthServiceId, "OAuthServiceId");
        AssertEqual("http://localhost:4794/signin/callback", defaults.OAuthRedirectUri, "OAuthRedirectUri");
        AssertEqual("https://account.samsung.com/mobile/account/check.do", defaults.OAuthAuthorizeBaseUrl, "OAuthAuthorizeBaseUrl");
        AssertEqual("https://account.samsung.com/membership/getProfileInfo.do", defaults.ProfileInfoUrl, "ProfileInfoUrl");
        AssertEqual("https://svdca.samsungqbe.com/apis/v3/authors", defaults.AuthorCertUrl, "AuthorCertUrl");
        AssertEqual("https://svdca.samsungqbe.com/apis/v3/distributors", defaults.DistributorCertUrl, "DistributorCertUrl");
        AssertEqual("https://svdca.samsungqbe.com/apis/v1/distributors", defaults.DeviceProfileUrl, "DeviceProfileUrl");
        AssertEqual("https://download.tizen.org/sdk/tizenstudio/official/extension_info.xml", defaults.ExtensionInfoUrl, "ExtensionInfoUrl");
        Assert(!defaults.AllowInsecureLoopback, "AllowInsecureLoopback should default to false");

        var flow = new SamsungOAuthFlow(defaults);
        var url = flow.BuildAuthorizeUrl();
        AssertEqual(
            "https://account.samsung.com/mobile/account/check.do?serviceID=v285zxnl3h&actionID=StartOAuth2&accessToken=Y&redirect_uri=http://localhost:4794/signin/callback",
            url,
            "BuildAuthorizeUrl");

        return Task.CompletedTask;
    }

    private static Task TestOAuthCallbackAllFourFormatsAndErrorsAsync()
    {
        // (a) Full redirected callback URL with %40 and + in email
        var resA = SamsungOAuthFlow.ParseCallbackInput(
            "http://localhost:4794/signin/callback?access_token=mock-tok-a&userId=user-001&inputEmailID=alice%2Btv%40example.com&expires_in=3600");
        AssertEqual("mock-tok-a", resA.AccessToken, "Format A token");
        AssertEqual("user-001", resA.UserId, "Format A userId");
        AssertEqual("alice+tv@example.com", resA.Email, "Format A email");
        AssertEqual(3600, resA.ExpiresInSeconds ?? -1, "Format A expires_in");
        Assert(!resA.ToString().Contains("mock-tok-a", StringComparison.Ordinal), "ToString must redact AccessToken");

        // (b) Raw query string
        var resB = SamsungOAuthFlow.ParseCallbackInput(
            "access_token=mock-tok-b&userId=user-002&inputEmailID=bob%40example.com&access_token_expires_in=1800");
        AssertEqual("mock-tok-b", resB.AccessToken, "Format B token");
        AssertEqual("user-002", resB.UserId, "Format B userId");
        AssertEqual("bob@example.com", resB.Email, "Format B email");
        AssertEqual(1800, resB.ExpiresInSeconds ?? -1, "Format B expires_in");

        // (c1) URL with percent-encoded JSON code={...}
        var encodedCode = Uri.EscapeDataString("{\"access_token\":\"mock-tok-c1\",\"userId\":\"user-003\",\"inputEmailID\":\"carol%40example.com\",\"expires_in\":\"7200\"}");
        var resC1 = SamsungOAuthFlow.ParseCallbackInput($"http://localhost:4794/signin/callback?close=true&code={encodedCode}");
        AssertEqual("mock-tok-c1", resC1.AccessToken, "Format C1 token");
        AssertEqual("user-003", resC1.UserId, "Format C1 userId");
        AssertEqual("carol@example.com", resC1.Email, "Format C1 email");
        AssertEqual(7200, resC1.ExpiresInSeconds ?? -1, "Format C1 expires_in");

        // (c2) Form body with raw JSON code={...}
        var resC2 = SamsungOAuthFlow.ParseCallbackInput(
            "close=true&code={\"access_token\":\"mock-tok-c2\",\"userId\":\"user-004\",\"inputEmailID\":\"dan%40example.com\"}&state=ok");
        AssertEqual("mock-tok-c2", resC2.AccessToken, "Format C2 token");
        AssertEqual("user-004", resC2.UserId, "Format C2 userId");
        AssertEqual("dan@example.com", resC2.Email, "Format C2 email");

        // (d) Raw JSON object (and missing email -> fallbackEmail or empty string)
        var resD1 = SamsungOAuthFlow.ParseCallbackInput(
            "{\"access_token\":\"mock-tok-d\",\"userId\":\"user-005\",\"inputEmailID\":\"eve%40example.com\",\"access_token_expires_in\":900}");
        AssertEqual("mock-tok-d", resD1.AccessToken, "Format D token");
        AssertEqual("user-005", resD1.UserId, "Format D userId");
        AssertEqual("eve@example.com", resD1.Email, "Format D email");
        AssertEqual(900, resD1.ExpiresInSeconds ?? -1, "Format D expires_in");

        var resNoEmail = SamsungOAuthFlow.ParseCallbackInput("{\"access_token\":\"mock-tok-e\",\"userId\":\"user-006\"}");
        AssertEqual(string.Empty, resNoEmail.Email, "Missing email without fallback should be empty");

        var resFallbackEmail = SamsungOAuthFlow.ParseCallbackInput(
            "{\"access_token\":\"mock-tok-e\",\"userId\":\"user-006\"}",
            fallbackEmail: "fallback%40example.com");
        AssertEqual("fallback@example.com", resFallbackEmail.Email, "Fallback email should be decoded");

        // (e) DevTools Copy as cURL (POSIX bash) with --data-raw
        var curlBash =
            "curl 'http://localhost:4794/signin/callback' \\\n" +
            "  -H 'Content-Type: application/x-www-form-urlencoded' \\\n" +
            $"  --data-raw 'state=accountcheckdogeneratedstatetext&code={encodedCode}'";
        var resCurlBash = SamsungOAuthFlow.ParseCallbackInput(curlBash);
        AssertEqual("mock-tok-c1", resCurlBash.AccessToken, "Copy as cURL (bash) token");
        AssertEqual("user-003", resCurlBash.UserId, "Copy as cURL (bash) userId");
        AssertEqual("carol@example.com", resCurlBash.Email, "Copy as cURL (bash) email");

        // (f) DevTools Copy as cURL (Windows cmd with ^ escapes)
        var cmdEncoded = encodedCode.Replace("%", "^%", StringComparison.Ordinal);
        var curlCmd =
            "curl ^\"http://localhost:4794/signin/callback^\" ^\r\n" +
            "  -H ^\"Content-Type: application/x-www-form-urlencoded^\" ^\r\n" +
            $"  --data-raw ^\"state=accountcheckdogeneratedstatetext^&code={cmdEncoded}^\"";
        var resCurlCmd = SamsungOAuthFlow.ParseCallbackInput(curlCmd);
        AssertEqual("mock-tok-c1", resCurlCmd.AccessToken, "Copy as cURL (cmd) token");
        AssertEqual("user-003", resCurlCmd.UserId, "Copy as cURL (cmd) userId");

        // (g) DevTools Copy as PowerShell
        var psCmd =
            $"Invoke-WebRequest -UseBasicParsing -Uri \"http://localhost:4794/signin/callback\" -Method \"POST\" -Body \"state=ok&code={encodedCode}\"";
        var resPs = SamsungOAuthFlow.ParseCallbackInput(psCmd);
        AssertEqual("mock-tok-c1", resPs.AccessToken, "Copy as PowerShell token");
        AssertEqual("user-003", resPs.UserId, "Copy as PowerShell userId");

        // (h) DevTools Copy as fetch
        var fetchSnippet =
            "fetch(\"http://localhost:4794/signin/callback\", {\n" +
            "  \"method\": \"POST\",\n" +
            $"  \"body\": \"state=ok&code={encodedCode}\"\n" +
            "});";
        var resFetch = SamsungOAuthFlow.ParseCallbackInput(fetchSnippet);
        AssertEqual("mock-tok-c1", resFetch.AccessToken, "Copy as fetch token");
        AssertEqual("user-003", resFetch.UserId, "Copy as fetch userId");

        // (i) Raw HTTP POST request with headers and blank line
        var rawHttp =
            "POST /signin/callback HTTP/1.1\r\n" +
            "Host: localhost:4794\r\n" +
            "Content-Type: application/x-www-form-urlencoded\r\n\r\n" +
            $"state=ok&code={encodedCode}";
        var resRawHttp = SamsungOAuthFlow.ParseCallbackInput(rawHttp);
        AssertEqual("mock-tok-c1", resRawHttp.AccessToken, "Raw HTTP POST token");
        AssertEqual("user-003", resRawHttp.UserId, "Raw HTTP POST userId");

        // (j) DevTools parsed Form Data rows (`code: {...}`) and quoted JSON string
        var formRows =
            "state: accountcheckdogeneratedstatetext\n" +
            "code: {\"access_token\":\"mock-tok-rows\",\"userId\":\"user-009\",\"inputEmailID\":\"rows%40example.com\"}";
        var resRows = SamsungOAuthFlow.ParseCallbackInput(formRows);
        AssertEqual("mock-tok-rows", resRows.AccessToken, "DevTools colon rows token");
        AssertEqual("user-009", resRows.UserId, "DevTools colon rows userId");
        AssertEqual("rows@example.com", resRows.Email, "DevTools colon rows email");

        var quotedJson = JsonSerializer.Serialize("{\"access_token\":\"mock-tok-quoted\",\"userId\":\"user-010\",\"inputEmailID\":\"q%40example.com\"}");
        var resQuoted = SamsungOAuthFlow.ParseCallbackInput(quotedJson);
        AssertEqual("mock-tok-quoted", resQuoted.AccessToken, "Quoted JSON string token");
        AssertEqual("user-010", resQuoted.UserId, "Quoted JSON string userId");

        // good-test: review finding — colon row with opaque token containing `&error=SECRET&`
        // must parse as colon row (not form query), and error messages must never interpolate callback error values.
        var colonWithErrorLikeToken = "code: {\"access_token\":\"tok&error=SYNTHETIC_SECRET_1&x\",\"userId\":\"user-011\",\"inputEmailID\":\"c%40example.com\"}";
        var resColonErr = SamsungOAuthFlow.ParseCallbackInput(colonWithErrorLikeToken);
        AssertEqual("tok&error=SYNTHETIC_SECRET_1&x", resColonErr.AccessToken, "Colon row opaque token with &error=");
        AssertEqual("user-011", resColonErr.UserId, "Colon row userId");

        var exCallbackError = AssertThrows<FormatException>(() =>
            SamsungOAuthFlow.ParseCallbackInput("error=SYNTHETIC_SECRET_2&errorCode=SYNTHETIC_SECRET_3"));
        Assert(!exCallbackError.Message.Contains("SYNTHETIC_SECRET_2", StringComparison.Ordinal), "Error must never echo callback error");
        Assert(!exCallbackError.Message.Contains("SYNTHETIC_SECRET_3", StringComparison.Ordinal), "Error must never echo callback errorCode");

        // good-test: review finding — form-encoded JSON with spaces (`+` outside strings) must preserve
        // `%2B` as `+` (not turn into space), and colon rows must preserve literal `%40` in opaque tokens.
        var spacedFormEncoded =
            "state=ok&code=" + WebUtility.UrlEncode("{\"access_token\": \"A+B\", \"userId\": \"user-012\", \"inputEmailID\": \"a+tag@example.com\"}");
        var resSpacedForm = SamsungOAuthFlow.ParseCallbackInput(spacedFormEncoded);
        AssertEqual("A+B", resSpacedForm.AccessToken, "Form-encoded JSON with spaces preserves + in token");
        AssertEqual("a+tag@example.com", resSpacedForm.Email, "Form-encoded JSON with spaces preserves + in email");

        var colonLiteralPercent = "code: {\"access_token\":\"tok%40literal+1\",\"userId\":\"user-013\",\"inputEmailID\":\"p%40example.com\"}";
        var resColonPercent = SamsungOAuthFlow.ParseCallbackInput(colonLiteralPercent);
        AssertEqual("tok%40literal+1", resColonPercent.AccessToken, "Colon row preserves literal %40 and + in opaque token");
        AssertEqual("p@example.com", resColonPercent.Email, "Colon row still decodes %40 in email");

        // good-test: Samsung sends the OAuth token via HTTP POST, so copying the bare address bar
        // URL leaves no query parameters and must be distinguished clearly from other errors.
        AssertThrows<BareCallbackUrlException>(() =>
            SamsungOAuthFlow.ParseCallbackInput("http://localhost:4794/signin/callback"));
        AssertThrows<BareCallbackUrlException>(() =>
            SamsungOAuthFlow.ParseCallbackInput("http://localhost:4794/signin/callback?"));
        AssertThrows<BareCallbackUrlException>(() =>
            SamsungOAuthFlow.ParseCallbackInput("http://localhost:4794/"));
        AssertThrows<BareCallbackUrlException>(() =>
            SamsungOAuthFlow.ParseCallbackInput("http://127.0.0.1:4794/signin/callback"));

        // Oversized payload rejected without echoing content
        var oversized = "access_token=secret-oversized-" + new string('x', 70 * 1024);
        var exOversized = AssertThrows<FormatException>(() => SamsungOAuthFlow.ParseCallbackInput(oversized));
        Assert(!exOversized.Message.Contains("secret-oversized", StringComparison.Ordinal), "Oversized error must not echo input");

        // Fail closed when access_token or userId is missing (and never echo secret)
        var exMissingToken = AssertThrows<FormatException>(() =>
            SamsungOAuthFlow.ParseCallbackInput("userId=user-007&inputEmailID=test%40example.com"));
        Assert(exMissingToken.Message.Contains("access_token", StringComparison.OrdinalIgnoreCase), "Missing token error text");

        var exMissingUser = AssertThrows<FormatException>(() =>
            SamsungOAuthFlow.ParseCallbackInput("access_token=secret-must-not-leak&inputEmailID=test%40example.com"));
        Assert(!exMissingUser.Message.Contains("secret-must-not-leak", StringComparison.Ordinal), "Exception must never echo access_token");

        AssertThrows<FormatException>(() => SamsungOAuthFlow.ParseCallbackInput("   "));

        return Task.CompletedTask;
    }

    private static async Task TestOAuthProfileEmailFallbackAsync()
    {
        await using var server = new MockSamsungCertServer();
        server.ProfileEmail = "fetched%40example.com";
        var flow = new SamsungOAuthFlow(server.CreateEndpoints());
        using var http = new HttpClient();

        var email = await flow.TryFetchProfileEmailAsync("mock-tok-profile", "user-profile-1", http);
        AssertEqual("fetched@example.com", email, "Profile email lookup");
        AssertEqual(1, server.ProfileRequestCount, "Profile endpoint hit once");
    }

    private static async Task TestOAuthLoopbackGetAndPostCaptureAsync()
    {
        using var http = new HttpClient();

        // 1. GET callback
        var getPort = MockSamsungCertServer.AllocateFreePort();
        var getEndpoints = new SamsungCertEndpoints(
            oAuthRedirectUri: $"http://127.0.0.1:{getPort}/signin/callback",
            allowInsecureLoopback: true);
        var getFlow = new SamsungOAuthFlow(getEndpoints);
        var getListening = new TaskCompletionSource<Uri>(TaskCreationOptions.RunContinuationsAsynchronously);

        var getTask = getFlow.WaitForLoopbackCallbackAsync(
            TimeSpan.FromSeconds(5),
            overridePort: getPort,
            fallbackEmail: null,
            onListening: uri => getListening.TrySetResult(uri));

        var boundGetUri = await getListening.Task;
        var getResponse = await http.GetAsync(
            $"{boundGetUri}?access_token=loopback-get-tok&userId=u-loop-1&inputEmailID=loop%40example.com");
        AssertEqual(HttpStatusCode.OK, getResponse.StatusCode, "GET loopback response code");
        AssertEqual("no-referrer", getResponse.Headers.GetValues("Referrer-Policy").Single(), "Loopback Referrer-Policy");
        AssertEqual("nosniff", getResponse.Headers.GetValues("X-Content-Type-Options").Single(), "Loopback X-Content-Type-Options");
        var getHtml = await getResponse.Content.ReadAsStringAsync();
        Assert(getHtml.Contains("Samsung Account sign-in received", StringComparison.Ordinal), "GET confirmation HTML");
        Assert(!getHtml.Contains("loopback-get-tok", StringComparison.Ordinal), "Default loopback HTML must not echo token");

        var getResult = await getTask;
        AssertEqual("loopback-get-tok", getResult.AccessToken, "Loopback GET token");
        AssertEqual("u-loop-1", getResult.UserId, "Loopback GET userId");
        AssertEqual("loop@example.com", getResult.Email, "Loopback GET email");

        // 2. POST form callback with JSON code={...} and custom successHtmlFactory
        var postPort = MockSamsungCertServer.AllocateFreePort();
        var postEndpoints = new SamsungCertEndpoints(
            oAuthRedirectUri: $"http://127.0.0.1:{postPort}/signin/callback",
            allowInsecureLoopback: true);
        var postFlow = new SamsungOAuthFlow(postEndpoints);
        var postListening = new TaskCompletionSource<Uri>(TaskCreationOptions.RunContinuationsAsynchronously);

        var postTask = postFlow.WaitForLoopbackCallbackAsync(
            TimeSpan.FromSeconds(5),
            overridePort: postPort,
            fallbackEmail: null,
            onListening: uri => postListening.TrySetResult(uri),
            successHtmlFactory: r => $"<html><body>CUSTOM:{r.UserId}</body></html>");

        var boundPostUri = await postListening.Task;
        var postContent = new FormUrlEncodedContent(new Dictionary<string, string>
        {
            ["close"] = "true",
            ["code"] = "{\"access_token\":\"loopback-post-tok\",\"userId\":\"u-loop-2\",\"inputEmailID\":\"post%40example.com\"}"
        });
        var postResponse = await http.PostAsync(boundPostUri, postContent);
        AssertEqual(HttpStatusCode.OK, postResponse.StatusCode, "POST loopback response code");
        var postHtml = await postResponse.Content.ReadAsStringAsync();
        Assert(postHtml.Contains("CUSTOM:u-loop-2", StringComparison.Ordinal), "Custom successHtmlFactory used");

        var postResult = await postTask;
        AssertEqual("loopback-post-tok", postResult.AccessToken, "Loopback POST token");
        AssertEqual("u-loop-2", postResult.UserId, "Loopback POST userId");
        AssertEqual("post@example.com", postResult.Email, "Loopback POST email");

        // Verify listener closed immediately after callback
        await AssertThrowsAsync<HttpRequestException>(() => http.GetAsync(boundPostUri));

        // 3. Timeout throws TimeoutException and cleans up listener
        var timeoutPort = MockSamsungCertServer.AllocateFreePort();
        var timeoutFlow = new SamsungOAuthFlow(new SamsungCertEndpoints(
            oAuthRedirectUri: $"http://127.0.0.1:{timeoutPort}/signin/callback",
            allowInsecureLoopback: true));
        await AssertThrowsAsync<TimeoutException>(() =>
            timeoutFlow.WaitForLoopbackCallbackAsync(TimeSpan.FromMilliseconds(150)));
    }

    private static async Task TestCaStoreNestedZipDownloadCacheAndHttpsGuardAsync()
    {
        await using var server = new MockSamsungCertServer();
        using var http = new HttpClient();

        var tempDir = CreateTempDir();
        try
        {
            var caDir = Path.Combine(tempDir, "ca");
            var store = new SamsungCaStore(server.CreateEndpoints());

            // First fetch downloads from mock server
            using (var first = await store.EnsureCaCertificatesAsync(caDir, http))
            {
                Assert(!first.LoadedFromCache, "First CA fetch should download from server");
                AssertEqual(1, server.ExtensionInfoRequestCount, "extension_info.xml fetched once");
                AssertEqual(1, server.ExtensionZipRequestCount, "extension zip fetched once");
                AssertEqual(server.AuthorCaCert.Thumbprint, first.AuthorCa.Thumbprint, "Author CA thumbprint");
                AssertEqual(server.PublicDistributorCaCert.Thumbprint, first.PublicDistributorCa.Thumbprint, "Public CA thumbprint");
                AssertEqual(server.PartnerDistributorCaCert.Thumbprint, first.PartnerDistributorCa.Thumbprint, "Partner CA thumbprint");
                Assert(File.Exists(first.AuthorCaPath), "Cached author CA file exists");
                Assert(File.Exists(first.PublicDistributorCaPath), "Cached public CA file exists");
                Assert(File.Exists(first.PartnerDistributorCaPath), "Cached partner CA file exists");
            }

            // Second fetch loads from disk cache with zero network requests
            using (var second = await store.EnsureCaCertificatesAsync(caDir, http))
            {
                Assert(second.LoadedFromCache, "Second CA fetch should hit cache");
                AssertEqual(1, server.ExtensionInfoRequestCount, "No extra extension_info.xml request on cache hit");
                AssertEqual(1, server.ExtensionZipRequestCount, "No extra zip request on cache hit");
                AssertEqual(server.AuthorCaCert.Thumbprint, second.AuthorCa.Thumbprint, "Cached author CA thumbprint");
            }

            // Corrupt cached file triggers automatic re-download and repair
            File.WriteAllText(Path.Combine(caDir, SamsungCaStore.AuthorCaFileName), "not-a-cert");
            using (var repaired = await store.EnsureCaCertificatesAsync(caDir, http))
            {
                Assert(!repaired.LoadedFromCache, "Corrupt cache should trigger re-download");
                AssertEqual(2, server.ExtensionInfoRequestCount, "extension_info.xml re-fetched after corruption");
                AssertEqual(server.AuthorCaCert.Thumbprint, repaired.AuthorCa.Thumbprint, "Repaired author CA thumbprint");
            }

            // HTTPS guard: reject http://127.0.0.1 when AllowInsecureLoopback == false
            var strictStore = new SamsungCaStore(server.CreateEndpoints(allowInsecureLoopback: false));
            var strictDir = Path.Combine(tempDir, "strict-ca");
            await AssertThrowsAsync<InvalidOperationException>(() => strictStore.EnsureCaCertificatesAsync(strictDir, http));

            // HTTPS guard: reject foreign non-loopback http:// even when AllowInsecureLoopback == true
            server.OverrideRepositoryUrl = "http://example.com/malicious.zip";
            var foreignDir = Path.Combine(tempDir, "foreign-ca");
            await AssertThrowsAsync<InvalidOperationException>(() => store.EnsureCaCertificatesAsync(foreignDir, http));
            server.OverrideRepositoryUrl = null;
        }
        finally
        {
            TryDeleteDir(tempDir);
        }
    }

    private static async Task TestCaStorePrefersBinaryCertAddonAsync()
    {
        await using var server = new MockSamsungCertServer(strayCertAddonFirst: true);
        using var http = new HttpClient();

        var tempDir = CreateTempDir();
        try
        {
            var store = new SamsungCaStore(server.CreateEndpoints());
            using var bundle = await store.EnsureCaCertificatesAsync(Path.Combine(tempDir, "ca"), http);
            AssertEqual(server.AuthorCaCert.Thumbprint, bundle.AuthorCa.Thumbprint, "Author CA from binary/ add-on");
            AssertEqual(server.PublicDistributorCaCert.Thumbprint, bundle.PublicDistributorCa.Thumbprint, "Public CA from binary/ add-on");
            AssertEqual(server.PartnerDistributorCaCert.Thumbprint, bundle.PartnerDistributorCa.Thumbprint, "Partner CA from binary/ add-on");
        }
        finally
        {
            TryDeleteDir(tempDir);
        }
    }

    private static Task TestValidateDuidsBoundsAndDedupeAsync()
    {
        var deduped = SamsungCertClient.ValidateDuids(["  TVDUID0001  ", "TVDUID0002", "TVDUID0001", "TV_DUID-03"]);
        AssertEqual(3, deduped.Count, "Deduplicated DUID count");
        AssertEqual("TVDUID0001", deduped[0], "DUID order 0");
        AssertEqual("TVDUID0002", deduped[1], "DUID order 1");
        AssertEqual("TV_DUID-03", deduped[2], "DUID order 2");

        // 0 DUIDs rejected
        AssertThrows<ArgumentOutOfRangeException>(() => SamsungCertClient.ValidateDuids(Array.Empty<string>()));

        // Exactly 50 unique DUIDs (+ 1 duplicate) accepted
        var fiftyPlusDup = Enumerable.Range(1, 50).Select(i => $"TVDUID{i:D6}").Append("TVDUID000001").ToList();
        var fiftyValid = SamsungCertClient.ValidateDuids(fiftyPlusDup);
        AssertEqual(50, fiftyValid.Count, "50 unique DUIDs accepted");

        // 51 unique DUIDs rejected
        var fiftyOne = Enumerable.Range(1, 51).Select(i => $"TVDUID{i:D6}").ToList();
        AssertThrows<ArgumentOutOfRangeException>(() => SamsungCertClient.ValidateDuids(fiftyOne));

        // Invalid syntax/length rejected
        AssertThrows<ArgumentException>(() => SamsungCertClient.ValidateDuids(["SHORT"]));
        AssertThrows<ArgumentException>(() => SamsungCertClient.ValidateDuids(["INVALID$DUID"]));
        AssertThrows<ArgumentException>(() => SamsungCertClient.ValidateDuids([new string('A', 65)]));

        return Task.CompletedTask;
    }

    private static Task TestCsrGenerationAndUppercaseUrnAsn1SanAsync()
    {
        // Author CSR
        var (authorKey, authorCsrPem) = SamsungCertClient.CreateAuthorCsr(
            new AuthorCsrInfo("Herald Developer", OrganizationalUnit: "TV", Organization: "Herald", Locality: "Austin", StateOrProvince: "TX", Country: "US"));
        using (authorKey)
        {
            AssertEqual(2048, authorKey.KeySize, "Author RSA key size");
            Assert(authorCsrPem.StartsWith("-----BEGIN CERTIFICATE REQUEST-----", StringComparison.Ordinal), "Author CSR PEM header");

            var parsedAuthor = CertificateRequest.LoadSigningRequestPem(
                authorCsrPem,
                HashAlgorithmName.SHA512,
                CertificateRequestLoadOptions.Default,
                RSASignaturePadding.Pkcs1);
            var dn = parsedAuthor.SubjectName.Name;
            Assert(dn.Contains("CN=Herald Developer", StringComparison.Ordinal), "Author CSR CN");
            Assert(dn.Contains("O=Herald", StringComparison.Ordinal), "Author CSR O");
            Assert(dn.Contains("C=US", StringComparison.Ordinal), "Author CSR C");
        }

        // Distributor CSR with direct ASN.1 DER inspection confirming uppercase URN:tizen:* preservation
        var duids = new[] { "SAMSUNGQ80D01", "SAMSUNGS95D02" };
        var (distKey, distCsrPem) = SamsungCertClient.CreateDistributorCsr("Dev.User@Example.COM", duids);
        using (distKey)
        {
            AssertEqual(2048, distKey.KeySize, "Distributor RSA key size");
            var parsedDist = CertificateRequest.LoadSigningRequestPem(
                distCsrPem,
                HashAlgorithmName.SHA512,
                CertificateRequestLoadOptions.UnsafeLoadCertificateExtensions,
                RSASignaturePadding.Pkcs1);

            // Inspect Subject DN directly via AsnReader for CN=TizenSDK and Email OID 1.2.840.113549.1.9.1
            var subjectValues = ReadSubjectRdns(parsedDist.SubjectName.RawData);
            AssertEqual("TizenSDK", subjectValues["2.5.4.3"], "Distributor CSR CN=TizenSDK");
            AssertEqual("Dev.User@Example.COM", subjectValues[SamsungCertClient.EmailAddressOid], "Distributor CSR Email OID");

            // Inspect SAN extension (OID 2.5.29.17) directly via AsnReader
            var sanExt = parsedDist.CertificateExtensions.Single(e => e.Oid?.Value == SamsungCertClient.SubjectAltNameOid);
            var reader = new AsnReader(sanExt.RawData, AsnEncodingRules.DER);
            var seq = reader.ReadSequence();
            reader.ThrowIfNotEmpty();

            var uriTag = new Asn1Tag(TagClass.ContextSpecific, 6, isConstructed: false);
            var rawEntries = new List<string>();
            while (seq.HasData)
            {
                AssertEqual(uriTag, seq.PeekTag(), "SAN entry tag must be context-specific primitive [6]");
                rawEntries.Add(seq.ReadCharacterString(UniversalTagNumber.IA5String, uriTag));
            }

            AssertEqual(3, rawEntries.Count, "SAN URI count");
            AssertEqual("URN:tizen:packageid=", rawEntries[0], "Exact uppercase URN:tizen:packageid=");
            AssertEqual("URN:tizen:deviceid=SAMSUNGQ80D01", rawEntries[1], "Exact uppercase URN:tizen:deviceid= #1");
            AssertEqual("URN:tizen:deviceid=SAMSUNGS95D02", rawEntries[2], "Exact uppercase URN:tizen:deviceid= #2");

            // Cross-check helper matches
            var helperUris = SamsungCertClient.ReadCsrSanUris(distCsrPem);
            AssertEqual(3, helperUris.Count, "ReadCsrSanUris count");
            AssertEqual("URN:tizen:packageid=", helperUris[0], "ReadCsrSanUris[0]");
        }

        return Task.CompletedTask;
    }

    private static async Task TestRemoteCertRequestPkcs12ChainAndErrorsAsync()
    {
        await using var server = new MockSamsungCertServer();
        using var http = new HttpClient();
        var endpoints = server.CreateEndpoints();
        var client = new SamsungCertClient(http, endpoints);

        // Request Author cert and build PKCS#12 chain
        var (authorKey, authorCsr) = SamsungCertClient.CreateAuthorCsr(new AuthorCsrInfo("Herald"));
        using (authorKey)
        {
            using var authorLeaf = await client.RequestAuthorCertAsync("mock-tok-1", "uid-1", authorCsr);
            AssertEqual("author.csr", server.LastAuthorCsrFileName, "Author CSR upload filename");
            AssertEqual("VD", server.LastAuthorFields!["platform"], "Author platform field");

            var p12 = SamsungCertClient.BuildPkcs12(authorLeaf, authorKey, server.AuthorCaCert, "p12-pass-01");
            VerifyPkcs12RoundTrip(p12, "p12-pass-01", authorLeaf, server.AuthorCaCert);
        }

        // Request Distributor cert (Partner privilege) and build PKCS#12 chain
        var (distKey, distCsr) = SamsungCertClient.CreateDistributorCsr("partner@example.com", ["PARTNERDUID01"]);
        using (distKey)
        {
            using var distLeaf = await client.RequestDistributorCertAsync(
                "mock-tok-2",
                "uid-2",
                SamsungPrivilegeLevel.Partner,
                distCsr);
            AssertEqual("distributor.csr", server.LastDistributorCsrFileName, "Distributor CSR upload filename");
            AssertEqual("Partner", server.LastDistributorFields!["privilege_level"], "Distributor privilege_level");
            AssertEqual("Individual", server.LastDistributorFields!["developer_type"], "Distributor developer_type");
            AssertEqual("VD", server.LastDistributorFields!["platform"], "Distributor platform");

            var sanUris = SamsungCertClient.ReadSanUris(distLeaf);
            Assert(sanUris.Contains("URN:tizen:packageid=", StringComparer.Ordinal), "Issued distributor leaf preserves packageid SAN");
            Assert(sanUris.Contains("URN:tizen:deviceid=PARTNERDUID01", StringComparer.Ordinal), "Issued distributor leaf preserves deviceid SAN");

            var p12 = SamsungCertClient.BuildPkcs12(distLeaf, distKey, server.PartnerDistributorCaCert, "p12-pass-02");
            VerifyPkcs12RoundTrip(p12, "p12-pass-02", distLeaf, server.PartnerDistributorCaCert);
        }

        // Verify HTTP 429 rate-limit handling
        server.NextAuthorError = (HttpStatusCode.TooManyRequests, "{\"errorCode\":\"RATE_LIMIT\",\"message\":\"Too many requests\"}", 60);
        var (errKey, errCsr) = SamsungCertClient.CreateAuthorCsr(new AuthorCsrInfo("RateLimitTest"));
        using (errKey)
        {
            var ex429 = await AssertThrowsAsync<SamsungCertRequestException>(() =>
                client.RequestAuthorCertAsync("secret-token-429", "uid-3", errCsr));
            AssertEqual(HttpStatusCode.TooManyRequests, ex429.StatusCode ?? 0, "429 status code");
            AssertEqual(TimeSpan.FromSeconds(60), ex429.RetryAfter ?? TimeSpan.Zero, "Retry-After parsed");
            AssertEqual("RATE_LIMIT", ex429.ErrorCode, "ErrorCode parsed");
            Assert(!ex429.Message.Contains("secret-token-429", StringComparison.Ordinal), "429 message must not leak token");
        }

        // Verify JSON 401 error scrubbing even if remote server echoes token
        server.NextDistributorError = (HttpStatusCode.Unauthorized, "{\"code\":\"AUTH_EXPIRED\",\"message\":\"Token secret-token-401 expired\"}", null);
        var (errDistKey, errDistCsr) = SamsungCertClient.CreateDistributorCsr("err@example.com", ["ERRDUID00001"]);
        using (errDistKey)
        {
            var ex401 = await AssertThrowsAsync<SamsungCertRequestException>(() =>
                client.RequestDistributorCertAsync("secret-token-401", "uid-4", SamsungPrivilegeLevel.Public, errDistCsr));
            AssertEqual(HttpStatusCode.Unauthorized, ex401.StatusCode ?? 0, "401 status code");
            AssertEqual("AUTH_EXPIRED", ex401.ErrorCode, "401 error code");
            Assert(!ex401.Message.Contains("secret-token-401", StringComparison.Ordinal), "401 message must redact echoed token");
        }
    }

    private static async Task TestProfileStoreProvisionExpandReuseAuthorAndNoTokenLeakAsync()
    {
        await using var server = new MockSamsungCertServer();
        using var http = new HttpClient();
        var endpoints = server.CreateEndpoints();
        var certClient = new SamsungCertClient(http, endpoints);
        var caStore = new SamsungCaStore(endpoints);

        var tempDir = CreateTempDir();
        try
        {
            var store = new CertificateProfileStore(tempDir);
            const string mockToken1 = "transient-oauth-val-first-9911";
            const string mockToken2 = "transient-oauth-val-second-9922";

            var oauth1 = new SamsungOAuthResult(mockToken1, "samsung-user-1", "owner@example.com", 3600);
            var created = await store.ProvisionOrExpandAsync(
                profileName: "default",
                oauth: oauth1,
                authorName: "Herald Home",
                targetDuids: ["LIVINGROOM01"],
                privilegeLevel: SamsungPrivilegeLevel.Public,
                certClient: certClient,
                caStore: caStore,
                http: http);

            AssertEqual("default", created.Name, "Profile name");
            AssertEqual("Herald Home", created.AuthorName, "Author name");
            AssertEqual("owner@example.com", created.Email, "Profile email");
            AssertEqual(SamsungPrivilegeLevel.Public, created.PrivilegeLevel, "Privilege level");
            AssertEqual(1, created.Duids.Count, "Initial DUID count");
            AssertEqual("LIVINGROOM01", created.Duids[0], "Initial DUID");
            AssertEqual(1, server.AuthorRequestCount, "Author requested once initially");
            AssertEqual(1, server.DistributorRequestCount, "Distributor requested once initially");

            // Verify Unix 0600 file permissions
            var authorP12Path = store.GetAuthorP12Path("default");
            var distP12Path = store.GetDistributorP12Path("default");
            var keyPath = store.GetKeystoreKeyPath("default");
            var jsonPath = store.GetProfileJsonPath("default");
            if (!OperatingSystem.IsWindows())
            {
                var expectedMode = UnixFileMode.UserRead | UnixFileMode.UserWrite;
                AssertEqual(expectedMode, File.GetUnixFileMode(authorP12Path), "author.p12 mode 0600");
                AssertEqual(expectedMode, File.GetUnixFileMode(distP12Path), "distributor.p12 mode 0600");
                AssertEqual(expectedMode, File.GetUnixFileMode(keyPath), "keystore.key mode 0600");
                AssertEqual(expectedMode, File.GetUnixFileMode(jsonPath), "profile.json mode 0600");
            }

            var initialAuthorP12Bytes = File.ReadAllBytes(authorP12Path);
            var initialThumbprint = created.AuthorThumbprintSha256;

            // Expand with 2nd TV DUID -> author.p12 must remain byte-for-byte identical, AuthorRequestCount stays 1
            var oauth2 = new SamsungOAuthResult(mockToken2, "samsung-user-1", "owner@example.com", 3600);
            var expanded = await store.ProvisionOrExpandAsync(
                profileName: "default",
                oauth: oauth2,
                authorName: "Herald Home",
                targetDuids: ["BEDROOMTV002", "LIVINGROOM01"],
                privilegeLevel: SamsungPrivilegeLevel.Public,
                certClient: certClient,
                caStore: caStore,
                http: http);

            AssertEqual(1, server.AuthorRequestCount, "Author endpoint must NOT be called during DUID expansion");
            AssertEqual(2, server.DistributorRequestCount, "Distributor endpoint called on expansion");
            AssertEqual(initialThumbprint, expanded.AuthorThumbprintSha256, "Author thumbprint preserved");
            Assert(initialAuthorP12Bytes.SequenceEqual(File.ReadAllBytes(authorP12Path)), "author.p12 bytes untouched");
            AssertEqual(2, expanded.Duids.Count, "Expanded DUID count");
            AssertEqual("LIVINGROOM01", expanded.Duids[0], "Preserved DUID 0");
            AssertEqual("BEDROOMTV002", expanded.Duids[1], "Added DUID 1");

            // Confirm updated distributor.p12 leaf cert SAN contains both DUIDs
            var passphrase = store.ReadPassphrase("default");
            var distCollection = new X509Certificate2Collection();
            distCollection.Import(File.ReadAllBytes(distP12Path), passphrase, X509KeyStorageFlags.EphemeralKeySet);
            try
            {
                var distLeaf = distCollection.OfType<X509Certificate2>().Single(c => c.HasPrivateKey);
                var sanUris = SamsungCertClient.ReadSanUris(distLeaf);
                Assert(sanUris.Contains("URN:tizen:packageid=", StringComparer.Ordinal), "Expanded distributor SAN packageid");
                Assert(sanUris.Contains("URN:tizen:deviceid=LIVINGROOM01", StringComparer.Ordinal), "Expanded distributor SAN DUID 1");
                Assert(sanUris.Contains("URN:tizen:deviceid=BEDROOMTV002", StringComparer.Ordinal), "Expanded distributor SAN DUID 2");
            }
            finally
            {
                foreach (var c in distCollection)
                {
                    c.Dispose();
                }
            }

            // Expanding past 50 DUIDs fails closed without altering existing profile
            var overflowDuids = Enumerable.Range(1, 49).Select(i => $"OVERFLOW{i:D4}").ToList();
            await AssertThrowsAsync<ArgumentOutOfRangeException>(() =>
                store.ProvisionOrExpandAsync(
                    "default",
                    oauth2,
                    "Herald Home",
                    overflowDuids,
                    SamsungPrivilegeLevel.Public,
                    certClient,
                    caStore,
                    http));
            AssertEqual(2, store.Load("default")!.Duids.Count, "Existing profile unchanged after >50 rejection");

            // Verify List() returns the profile
            var listed = store.List();
            AssertEqual(1, listed.Count, "List() count");
            AssertEqual("default", listed[0].Name, "List()[0].Name");

            // Zero access_token persistence anywhere on disk under tempDir
            foreach (var file in Directory.EnumerateFiles(tempDir, "*", SearchOption.AllDirectories))
            {
                var raw = File.ReadAllBytes(file);
                var text = Encoding.UTF8.GetString(raw);
                Assert(!text.Contains(mockToken1, StringComparison.Ordinal), $"Token 1 leaked in {file}");
                Assert(!text.Contains(mockToken2, StringComparison.Ordinal), $"Token 2 leaked in {file}");
                Assert(!text.Contains("access_token", StringComparison.OrdinalIgnoreCase), $"access_token key found in {file}");
            }
        }
        finally
        {
            TryDeleteDir(tempDir);
        }
    }

    private static async Task TestProfileStoreEvaluateStatusAndNameValidationAsync()
    {
        await using var server = new MockSamsungCertServer();
        using var http = new HttpClient();
        var endpoints = server.CreateEndpoints();
        var certClient = new SamsungCertClient(http, endpoints);
        var caStore = new SamsungCaStore(endpoints);

        var tempDir = CreateTempDir();
        try
        {
            var store = new CertificateProfileStore(tempDir);

            // Unsafe profile names rejected
            AssertThrows<ArgumentException>(() => store.GetProfileDirectory("../escape"));
            AssertThrows<ArgumentException>(() => store.GetProfileDirectory("sub/name"));
            AssertThrows<ArgumentException>(() => store.GetProfileDirectory("bad name"));
            AssertThrows<ArgumentException>(() => store.GetProfileDirectory(new string('x', 49)));

            var oauth = new SamsungOAuthResult("mock-status-tok", "user-status", "status@example.com");
            var profile = await store.ProvisionOrExpandAsync(
                "living_room-1",
                oauth,
                "Herald",
                ["STATUSDUID01"],
                SamsungPrivilegeLevel.Public,
                certClient,
                caStore,
                http);

            var expiry = profile.AuthorNotAfterUtc < profile.DistributorNotAfterUtc
                ? profile.AuthorNotAfterUtc
                : profile.DistributorNotAfterUtc;

            AssertEqual(
                CertificateProfileStatus.Valid,
                store.EvaluateStatus(profile, "STATUSDUID01", expiry.AddDays(-60)),
                "Status Valid at 60d left");

            AssertEqual(
                CertificateProfileStatus.MissingDuid,
                store.EvaluateStatus(profile, "OTHERDUID002", expiry.AddDays(-60)),
                "Status MissingDuid");

            AssertEqual(
                CertificateProfileStatus.ExpiringSoon,
                store.EvaluateStatus(profile, "STATUSDUID01", expiry.AddDays(-30)),
                "Status ExpiringSoon at exact 30d boundary");

            AssertEqual(
                CertificateProfileStatus.ExpiringSoon,
                store.EvaluateStatus(profile, "STATUSDUID01", expiry.AddDays(-5)),
                "Status ExpiringSoon at 5d left");

            AssertEqual(
                CertificateProfileStatus.Expired,
                store.EvaluateStatus(profile, "STATUSDUID01", expiry.AddSeconds(1)),
                "Status Expired after NotAfterUtc");

            // Missing file triggers MissingFiles
            File.Delete(store.GetDistributorP12Path("living_room-1"));
            AssertEqual(
                CertificateProfileStatus.MissingFiles,
                store.EvaluateStatus(profile, "STATUSDUID01", expiry.AddDays(-60)),
                "Status MissingFiles when distributor.p12 deleted");
        }
        finally
        {
            TryDeleteDir(tempDir);
        }
    }

    private static async Task TestProfileStoreBackupExportImportAndZipSlipRejectionAsync()
    {
        await using var server = new MockSamsungCertServer();
        using var http = new HttpClient();
        var endpoints = server.CreateEndpoints();
        var certClient = new SamsungCertClient(http, endpoints);
        var caStore = new SamsungCaStore(endpoints);

        var sourceDir = CreateTempDir();
        var targetDir = CreateTempDir();
        try
        {
            var sourceStore = new CertificateProfileStore(sourceDir);
            var targetStore = new CertificateProfileStore(targetDir);

            var oauth = new SamsungOAuthResult("mock-backup-tok", "user-bkp", "backup@example.com");
            var original = await sourceStore.ProvisionOrExpandAsync(
                "backup_test",
                oauth,
                "Herald Backup",
                ["BACKUPDUID01", "BACKUPDUID02"],
                SamsungPrivilegeLevel.Public,
                certClient,
                caStore,
                http);

            var backupZip = Path.Combine(sourceDir, "backup_test.zip");
            sourceStore.ExportBackupZip("backup_test", backupZip);
            Assert(File.Exists(backupZip), "Exported backup zip exists");
            Assert(File.Exists(sourceStore.GetDeviceProfileXmlPath("backup_test")), "Source device-profile.xml exists");
            AssertEqual(1, server.DeviceProfileRequestCount, "Device profile requested once during provision");
            AssertEqual(server.LastDistributorCsrPem, server.LastDeviceProfileCsrPem, "Device profile uses identical distributor CSR");

            // Import into fresh target store
            var imported = targetStore.ImportBackupZip(backupZip, overwrite: false);
            AssertEqual(original.Name, imported.Name, "Imported profile name");
            AssertEqual(original.AuthorThumbprintSha256, imported.AuthorThumbprintSha256, "Imported author thumbprint");
            AssertEqual(2, imported.Duids.Count, "Imported DUID count");
            AssertEqual(
                CertificateProfileStatus.Valid,
                targetStore.EvaluateStatus(imported, "BACKUPDUID02"),
                "Imported profile valid");

            Assert(
                File.ReadAllBytes(sourceStore.GetAuthorP12Path("backup_test"))
                    .SequenceEqual(File.ReadAllBytes(targetStore.GetAuthorP12Path("backup_test"))),
                "Imported author.p12 matches byte-for-byte");
            Assert(
                File.Exists(targetStore.GetDeviceProfileXmlPath("backup_test")) &&
                File.ReadAllBytes(sourceStore.GetDeviceProfileXmlPath("backup_test"))
                    .SequenceEqual(File.ReadAllBytes(targetStore.GetDeviceProfileXmlPath("backup_test"))),
                "Imported device-profile.xml matches byte-for-byte");

            // Legacy 4-entry backup zip without device-profile.xml must still import cleanly
            var legacyZip = Path.Combine(sourceDir, "legacy-4entry.zip");
            CreateRawZip(legacyZip, new Dictionary<string, byte[]>
            {
                ["author.p12"] = File.ReadAllBytes(sourceStore.GetAuthorP12Path("backup_test")),
                ["distributor.p12"] = File.ReadAllBytes(sourceStore.GetDistributorP12Path("backup_test")),
                ["keystore.key"] = File.ReadAllBytes(sourceStore.GetKeystoreKeyPath("backup_test")),
                ["profile.json"] = File.ReadAllBytes(sourceStore.GetProfileJsonPath("backup_test"))
            });
            var legacyImported = targetStore.ImportBackupZip(legacyZip, overwrite: true);
            AssertEqual(original.AuthorThumbprintSha256, legacyImported.AuthorThumbprintSha256, "Legacy 4-entry backup import succeeded");
            Assert(!File.Exists(targetStore.GetDeviceProfileXmlPath("backup_test")), "Legacy overwrite removes stale device-profile.xml");

            // DTD / malformed device-profile.xml rejected
            AssertThrows<InvalidDataException>(() => SamsungCertClient.ValidateDeviceProfileXml(
                "<!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><root><Profile/><Signature/></root>"));
            AssertThrows<InvalidDataException>(() => SamsungCertClient.ValidateDeviceProfileXml("<root><Profile/></root>"));

            // Re-import without overwrite fails; with overwrite succeeds
            AssertThrows<IOException>(() => targetStore.ImportBackupZip(backupZip, overwrite: false));
            var overwritten = targetStore.ImportBackupZip(backupZip, overwrite: true);
            AssertEqual(original.AuthorThumbprintSha256, overwritten.AuthorThumbprintSha256, "Overwrite import succeeded");

            // Negative 1: Zip-slip entry rejected
            var slipZip = Path.Combine(sourceDir, "zip-slip.zip");
            CreateRawZip(slipZip, new Dictionary<string, byte[]>
            {
                ["../evil.txt"] = Encoding.UTF8.GetBytes("nope"),
                ["author.p12"] = File.ReadAllBytes(sourceStore.GetAuthorP12Path("backup_test")),
                ["distributor.p12"] = File.ReadAllBytes(sourceStore.GetDistributorP12Path("backup_test")),
                ["keystore.key"] = File.ReadAllBytes(sourceStore.GetKeystoreKeyPath("backup_test")),
                ["profile.json"] = File.ReadAllBytes(sourceStore.GetProfileJsonPath("backup_test"))
            });
            AssertThrows<InvalidDataException>(() => targetStore.ImportBackupZip(slipZip, overwrite: true));
            Assert(!File.Exists(Path.Combine(targetDir, "evil.txt")), "Zip-slip must not write outside target");

            // Negative 2: Missing required file rejected
            var missingZip = Path.Combine(sourceDir, "missing.zip");
            CreateRawZip(missingZip, new Dictionary<string, byte[]>
            {
                ["distributor.p12"] = File.ReadAllBytes(sourceStore.GetDistributorP12Path("backup_test")),
                ["keystore.key"] = File.ReadAllBytes(sourceStore.GetKeystoreKeyPath("backup_test")),
                ["profile.json"] = File.ReadAllBytes(sourceStore.GetProfileJsonPath("backup_test"))
            });
            AssertThrows<InvalidDataException>(() => targetStore.ImportBackupZip(missingZip, overwrite: true));

            // Negative 3: Corrupt PKCS#12 or wrong passphrase rejected before committing
            var corruptZip = Path.Combine(sourceDir, "corrupt.zip");
            CreateRawZip(corruptZip, new Dictionary<string, byte[]>
            {
                ["author.p12"] = File.ReadAllBytes(sourceStore.GetAuthorP12Path("backup_test")),
                ["distributor.p12"] = Encoding.UTF8.GetBytes("not-a-pkcs12"),
                ["keystore.key"] = File.ReadAllBytes(sourceStore.GetKeystoreKeyPath("backup_test")),
                ["profile.json"] = Encoding.UTF8.GetBytes(
                    File.ReadAllText(sourceStore.GetProfileJsonPath("backup_test")).Replace("backup_test", "corrupt_new"))
            });
            AssertThrows<InvalidDataException>(() => targetStore.ImportBackupZip(corruptZip, overwrite: false));
            Assert(targetStore.Load("corrupt_new") is null, "Failed import must not leave partial profile");

            // Negative 4: Unix symlink entry in backup zip rejected
            var symlinkZip = Path.Combine(sourceDir, "symlink.zip");
            using (var fs = File.Create(symlinkZip))
            using (var archive = new ZipArchive(fs, ZipArchiveMode.Create, leaveOpen: false))
            {
                var sym = archive.CreateEntry("author.p12");
                sym.ExternalAttributes = (0xA1FF << 16); // S_IFLNK
                using (var s = sym.Open())
                {
                    var target = Encoding.UTF8.GetBytes("/etc/passwd");
                    s.Write(target, 0, target.Length);
                }
            }
            AssertThrows<InvalidDataException>(() => targetStore.ImportBackupZip(symlinkZip, overwrite: true));
        }
        finally
        {
            TryDeleteDir(sourceDir);
            TryDeleteDir(targetDir);
        }
    }

    private static async Task TestReviewRegressionsAsync()
    {
        // 1. M2: OAuth error description embedding a token marker must NOT reflect the marker verbatim
        var errEx = AssertThrows<FormatException>(() =>
            SamsungOAuthFlow.ParseCallbackInput("error_description=SECRET_MARKER_XYZ999_LEAK"));
        Assert(!errEx.Message.Contains("SECRET_MARKER_XYZ999_LEAK", StringComparison.Ordinal),
            "OAuth error message must not reflect arbitrary error_description");

        // 1b. M2: JSON-wrapped PEM cert response parses cleanly, and 302 redirect fails closed
        await using (var certServerForJson = new MockSamsungCertServer())
        {
            int jsonPort = MockSamsungCertServer.AllocateFreePort();
            using var mini = new HttpListener();
            mini.Prefixes.Add($"http://127.0.0.1:{jsonPort}/");
            mini.Start();
            var pemText = PemEncoding.WriteString("CERTIFICATE", certServerForJson.AuthorCaCert.RawData);
            var jsonBody = System.Text.Json.JsonSerializer.Serialize(new { certificate = pemText });
            var serveTask = Task.Run(async () =>
            {
                for (int i = 0; i < 2; i++)
                {
                    var ctx = await mini.GetContextAsync().ConfigureAwait(false);
                    if (ctx.Request.Url?.AbsolutePath == "/redirect")
                    {
                        ctx.Response.StatusCode = 302;
                        ctx.Response.Headers["Location"] = "https://evil.example/steal";
                        ctx.Response.Close();
                    }
                    else
                    {
                        var bytes = Encoding.UTF8.GetBytes(jsonBody);
                        ctx.Response.StatusCode = 200;
                        ctx.Response.ContentType = "application/json";
                        ctx.Response.ContentLength64 = bytes.Length;
                        await ctx.Response.OutputStream.WriteAsync(bytes).ConfigureAwait(false);
                        ctx.Response.Close();
                    }
                }
            });

            using var safeHttp = SamsungCertEndpoints.CreateSafeHttpClient();
            var (tmpRsa, tmpCsr) = SamsungCertClient.CreateAuthorCsr(new AuthorCsrInfo("JsonTest"));
            using (tmpRsa)
            {
                var jsonEndpoints = new SamsungCertEndpoints(
                    authorCertUrl: $"http://127.0.0.1:{jsonPort}/json",
                    distributorCertUrl: $"http://127.0.0.1:{jsonPort}/redirect",
                    allowInsecureLoopback: true);
                var jsonClient = new SamsungCertClient(safeHttp, jsonEndpoints);
                using var parsedCert = await jsonClient.RequestAuthorCertAsync("tok-j", "uid-j", tmpCsr).ConfigureAwait(false);
                AssertEqual(certServerForJson.AuthorCaCert.Thumbprint, parsedCert.Thumbprint, "M2: JSON-wrapped PEM parsed");

                await AssertThrowsAsync<SamsungCertRequestException>(() =>
                    jsonClient.RequestDistributorCertAsync("tok-j", "uid-j", SamsungPrivilegeLevel.Public, tmpCsr));
            }
            await serveTask.ConfigureAwait(false);
            mini.Stop();
        }

        await using var server = new MockSamsungCertServer();
        var endpoints = server.CreateEndpoints();
        using var http = SamsungCertEndpoints.CreateSafeHttpClient();
        var caStore = new SamsungCaStore(endpoints);
        var certClient = new SamsungCertClient(http, endpoints);

        var dataDir = CreateTempDir();
        try
        {
            var store = new CertificateProfileStore(dataDir);
            var oauth = new SamsungOAuthResult("tok-reg-1", "uid-reg", "reg@example.com");

            var p1 = await store.ProvisionOrExpandAsync(
                "reg_profile", oauth, "HeraldReg", ["REGDUID0001"], SamsungPrivilegeLevel.Public, certClient, caStore, http);
            var authorBytesBefore = File.ReadAllBytes(store.GetAuthorP12Path("reg_profile"));
            int authorReqsBefore = server.AuthorRequestCount;

            // 2. H3: Deleting ONLY distributor.p12 must STILL preserve author.p12 untouched!
            File.Delete(store.GetDistributorP12Path("reg_profile"));
            var p2 = await store.ProvisionOrExpandAsync(
                "reg_profile", oauth, "HeraldReg", ["REGDUID0002"], SamsungPrivilegeLevel.Public, certClient, caStore, http);
            AssertEqual(authorReqsBefore, server.AuthorRequestCount, "H3: missing distributor.p12 must not request new author cert");
            Assert(authorBytesBefore.SequenceEqual(File.ReadAllBytes(store.GetAuthorP12Path("reg_profile"))),
                "H3: author.p12 must remain byte-for-byte identical");
            AssertEqual(2, p2.Duids.Count, "H3: recovered existing DUID plus new DUID");

            // 3. H3: Corrupting author.p12 must fail closed unless allowAuthorRotation=true
            var corruptDir = CreateTempDir();
            try
            {
                var cStore = new CertificateProfileStore(corruptDir);
                await cStore.ProvisionOrExpandAsync(
                    "corrupt_author", oauth, "HeraldReg", ["REGDUID0001"], SamsungPrivilegeLevel.Public, certClient, caStore, http);
                File.WriteAllBytes(cStore.GetAuthorP12Path("corrupt_author"), Encoding.UTF8.GetBytes("corrupted-bytes"));
                await AssertThrowsAsync<InvalidOperationException>(() =>
                    cStore.ProvisionOrExpandAsync(
                        "corrupt_author", oauth, "HeraldReg", ["REGDUID0002"], SamsungPrivilegeLevel.Public, certClient, caStore, http));
                // Explicit opt-in allowAuthorRotation=true succeeds
                var rotated = await cStore.ProvisionOrExpandAsync(
                    "corrupt_author", oauth, "HeraldReg", ["REGDUID0002"], SamsungPrivilegeLevel.Public, certClient, caStore, http,
                    allowAuthorRotation: true);
                AssertEqual(2, rotated.Duids.Count, "Explicit rotation preserves prior DUIDs");
            }
            finally
            {
                TryDeleteDir(corruptDir);
            }

            // 4. H4a: Two concurrent DUID expansions must NOT lose either DUID!
            var tA = store.ProvisionOrExpandAsync(
                "reg_profile", oauth, "HeraldReg", ["CONCDUID000A"], SamsungPrivilegeLevel.Public, certClient, caStore, http);
            var tB = store.ProvisionOrExpandAsync(
                "reg_profile", oauth, "HeraldReg", ["CONCDUID000B"], SamsungPrivilegeLevel.Public, certClient, caStore, http);
            await Task.WhenAll(tA, tB);
            var afterConc = store.Load("reg_profile")!;
            Assert(afterConc.Duids.Contains("CONCDUID000A", StringComparer.Ordinal), "H4: CONCDUID000A preserved after concurrent expansion");
            Assert(afterConc.Duids.Contains("CONCDUID000B", StringComparer.Ordinal), "H4: CONCDUID000B preserved after concurrent expansion");
            AssertEqual(4, afterConc.Duids.Count, "H4: all 4 DUIDs preserved");

            // 5. H4b: Swapping author.p12 into distributor.p12 slot in backup zip MUST be rejected!
            var swappedZip = Path.Combine(dataDir, "swapped-role.zip");
            CreateRawZip(swappedZip, new Dictionary<string, byte[]>
            {
                ["author.p12"] = File.ReadAllBytes(store.GetAuthorP12Path("reg_profile")),
                ["distributor.p12"] = File.ReadAllBytes(store.GetAuthorP12Path("reg_profile")),
                ["keystore.key"] = File.ReadAllBytes(store.GetKeystoreKeyPath("reg_profile")),
                ["profile.json"] = Encoding.UTF8.GetBytes(
                    File.ReadAllText(store.GetProfileJsonPath("reg_profile")).Replace("reg_profile", "swapped_profile"))
            });
            AssertThrows<InvalidDataException>(() => store.ImportBackupZip(swappedZip, overwrite: false));
            Assert(store.Load("swapped_profile") is null, "H4: swapped-role backup must not be committed");

            // 6. Re-review regression: ImportBackupZip without overwrite=true must NOT overwrite an existing author.p12 even when profile.json is missing
            string validBackupZip = Path.Combine(dataDir, "valid-backup.zip");
            store.ExportBackupZip("reg_profile", validBackupZip);
            byte[] savedAuthorBytes = File.ReadAllBytes(store.GetAuthorP12Path("reg_profile"));
            File.Delete(store.GetProfileJsonPath("reg_profile"));
            AssertThrows<IOException>(() => store.ImportBackupZip(validBackupZip, overwrite: false));
            Assert(File.ReadAllBytes(store.GetAuthorP12Path("reg_profile")).SequenceEqual(savedAuthorBytes),
                "ImportBackupZip(overwrite: false) must preserve existing author.p12 when profile.json is missing");
            // Restore profile.json via explicit overwrite=true
            store.ImportBackupZip(validBackupZip, overwrite: true);
            AssertEqual(CertificateProfileStatus.Valid, store.EvaluateStatus("reg_profile", "CONCDUID000A"), "Overwrite restore should succeed");

            // 7. Re-review regression: PKCS#12 with forged/mismatched CA (same Subject DN, different signing key) MUST be rejected by ImportBackupZip and EvaluateStatus
            string passphrase = File.ReadAllText(store.GetKeystoreKeyPath("reg_profile"), Encoding.UTF8).Trim();
            byte[] realDistBytes = File.ReadAllBytes(store.GetDistributorP12Path("reg_profile"));
            var distColl = new X509Certificate2Collection();
            distColl.Import(realDistBytes, passphrase, X509KeyStorageFlags.Exportable | X509KeyStorageFlags.EphemeralKeySet);
            X509Certificate2 realDistLeaf = distColl.OfType<X509Certificate2>().First(c => c.HasPrivateKey);
            using var rogueCaKey = RSA.Create(2048);
            var rogueCaReq = new CertificateRequest(realDistLeaf.IssuerName, rogueCaKey, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
            rogueCaReq.CertificateExtensions.Add(new X509BasicConstraintsExtension(true, false, 0, true));
            rogueCaReq.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.KeyCertSign, true));
            using var rogueCa = rogueCaReq.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddYears(2));
            using var rogueCaPub = new X509Certificate2(rogueCa.RawData);
            var mismatchedColl = new X509Certificate2Collection { realDistLeaf, rogueCaPub };
            byte[] mismatchedDistP12 = mismatchedColl.Export(X509ContentType.Pkcs12, passphrase)!;

            string badChainZip = Path.Combine(dataDir, "bad-chain.zip");
            CreateRawZip(badChainZip, new Dictionary<string, byte[]>
            {
                ["author.p12"] = File.ReadAllBytes(store.GetAuthorP12Path("reg_profile")),
                ["distributor.p12"] = mismatchedDistP12,
                ["keystore.key"] = File.ReadAllBytes(store.GetKeystoreKeyPath("reg_profile")),
                ["profile.json"] = Encoding.UTF8.GetBytes(
                    File.ReadAllText(store.GetProfileJsonPath("reg_profile")).Replace("reg_profile", "bad_chain_profile"))
            });
            AssertThrows<InvalidDataException>(() => store.ImportBackupZip(badChainZip, overwrite: false));

            // Even if tampered on disk, EvaluateStatus must NOT report Valid for a cryptographically mismatched chain.
            File.WriteAllBytes(store.GetDistributorP12Path("reg_profile"), mismatchedDistP12);
            AssertEqual(CertificateProfileStatus.MissingFiles, store.EvaluateStatus("reg_profile", "CONCDUID000A"),
                "EvaluateStatus must reject cryptographically mismatched CA chain");

            // 8. Re-review High #1: Stale profile.json listing only A while distributor.p12 covers A+B must NOT drop B when expanding with C
            var reconcileDir = CreateTempDir();
            try
            {
                var rStore = new CertificateProfileStore(reconcileDir);
                var ab = await rStore.ProvisionOrExpandAsync(
                    "reconcile", oauth, "HeraldReg", ["RECONCILE_A", "RECONCILE_B"], SamsungPrivilegeLevel.Public, certClient, caStore, http);
                AssertEqual(2, ab.Duids.Count, "Initial A+B DUID count");
                // Simulate stale profile.json missing RECONCILE_B while distributor.p12 still covers A+B
                var staleMeta = ab with { Duids = ["RECONCILE_A"] };
                File.WriteAllText(
                    rStore.GetProfileJsonPath("reconcile"),
                    JsonSerializer.Serialize(staleMeta, new JsonSerializerOptions { PropertyNamingPolicy = JsonNamingPolicy.CamelCase, WriteIndented = true }));
                var abc = await rStore.ProvisionOrExpandAsync(
                    "reconcile", oauth, "HeraldReg", ["RECONCILE_C"], SamsungPrivilegeLevel.Public, certClient, caStore, http);
                Assert(abc.Duids.Contains("RECONCILE_A", StringComparer.Ordinal), "RECONCILE_A preserved");
                Assert(abc.Duids.Contains("RECONCILE_B", StringComparer.Ordinal), "RECONCILE_B preserved from distributor.p12 SANs despite stale profile.json");
                Assert(abc.Duids.Contains("RECONCILE_C", StringComparer.Ordinal), "RECONCILE_C added");
                AssertEqual(CertificateProfileStatus.Valid, rStore.EvaluateStatus("reconcile", "RECONCILE_B"), "RECONCILE_B remains Valid");

                // Correction 1: Expansion receiving a future-dated distributor MUST throw AND preserve working files byte-for-byte
                byte[] prevDistBytes = File.ReadAllBytes(rStore.GetDistributorP12Path("reconcile"));
                byte[] prevJsonBytes = File.ReadAllBytes(rStore.GetProfileJsonPath("reconcile"));
                server.IssuedCertNotBeforeOffset = TimeSpan.FromDays(2);
                try
                {
                    await AssertThrowsAsync<InvalidDataException>(() =>
                        rStore.ProvisionOrExpandAsync(
                            "reconcile", oauth, "HeraldReg", ["RECONCILE_D"], SamsungPrivilegeLevel.Public, certClient, caStore, http));
                }
                finally
                {
                    server.IssuedCertNotBeforeOffset = TimeSpan.FromMinutes(-5);
                }
                Assert(File.ReadAllBytes(rStore.GetDistributorP12Path("reconcile")).SequenceEqual(prevDistBytes),
                    "Future-dated distributor expansion must preserve prior distributor.p12 byte-for-byte");
                Assert(File.ReadAllBytes(rStore.GetProfileJsonPath("reconcile")).SequenceEqual(prevJsonBytes),
                    "Future-dated distributor expansion must preserve prior profile.json byte-for-byte");
                AssertEqual(CertificateProfileStatus.Valid, rStore.EvaluateStatus("reconcile", "RECONCILE_B"),
                    "Working profile remains Valid after rejected future-dated expansion");

                // H4 delayed-delivery regression: distributor expires DURING response delivery -> must reject and preserve working profile!
                server.IssuedCertNotBeforeOffset = TimeSpan.FromSeconds(-2);
                server.IssuedCertValidity = TimeSpan.FromSeconds(1);
                server.PostDistributorSignDelay = TimeSpan.FromMilliseconds(1600);
                try
                {
                    await AssertThrowsAsync<InvalidDataException>(() =>
                        rStore.ProvisionOrExpandAsync(
                            "reconcile", oauth, "HeraldReg", ["RECONCILE_EXP"], SamsungPrivilegeLevel.Public, certClient, caStore, http));
                }
                finally
                {
                    server.IssuedCertNotBeforeOffset = TimeSpan.FromMinutes(-5);
                    server.IssuedCertValidity = TimeSpan.FromDays(365);
                    server.PostDistributorSignDelay = TimeSpan.Zero;
                }
                Assert(File.ReadAllBytes(rStore.GetDistributorP12Path("reconcile")).SequenceEqual(prevDistBytes),
                    "Delayed-delivery expired distributor must preserve prior distributor.p12 byte-for-byte");
                Assert(File.ReadAllBytes(rStore.GetProfileJsonPath("reconcile")).SequenceEqual(prevJsonBytes),
                    "Delayed-delivery expired distributor must preserve prior profile.json byte-for-byte");
                AssertEqual(CertificateProfileStatus.Valid, rStore.EvaluateStatus("reconcile", "RECONCILE_B"),
                    "Working profile remains Valid after delayed-delivery expired expansion");

                // H4 delayed-issuance regression: distributor becomes valid DURING response delivery -> must succeed!
                server.IssuedCertNotBeforeOffset = TimeSpan.FromSeconds(1);
                server.IssuedCertValidity = TimeSpan.FromDays(365);
                server.PostDistributorSignDelay = TimeSpan.FromMilliseconds(1600);
                try
                {
                    var delayedOk = await rStore.ProvisionOrExpandAsync(
                        "reconcile", oauth, "HeraldReg", ["RECONCILE_OK"], SamsungPrivilegeLevel.Public, certClient, caStore, http);
                    Assert(delayedOk.Duids.Contains("RECONCILE_OK", StringComparer.Ordinal),
                        "Delayed-issuance cert valid at validation time must succeed");
                }
                finally
                {
                    server.IssuedCertNotBeforeOffset = TimeSpan.FromMinutes(-5);
                    server.PostDistributorSignDelay = TimeSpan.Zero;
                }
                AssertEqual(CertificateProfileStatus.Valid, rStore.EvaluateStatus("reconcile", "RECONCILE_OK"),
                    "Delayed-issuance profile should evaluate Valid");

                // Correction 2: Explicit rotation with missing author.p12 + readable distributor.p12 (A+B+C) + stale metadata (A only) preserves B & C!
                File.Delete(rStore.GetAuthorP12Path("reconcile"));
                File.WriteAllText(
                    rStore.GetProfileJsonPath("reconcile"),
                    JsonSerializer.Serialize(staleMeta, new JsonSerializerOptions { PropertyNamingPolicy = JsonNamingPolicy.CamelCase, WriteIndented = true }));
                var rotatedReconciled = await rStore.ProvisionOrExpandAsync(
                    "reconcile", oauth, "HeraldReg", ["RECONCILE_E"], SamsungPrivilegeLevel.Public, certClient, caStore, http,
                    allowAuthorRotation: true);
                Assert(rotatedReconciled.Duids.Contains("RECONCILE_A", StringComparer.Ordinal), "Rotation preserves RECONCILE_A");
                Assert(rotatedReconciled.Duids.Contains("RECONCILE_B", StringComparer.Ordinal), "Rotation reconciles RECONCILE_B from distributor.p12");
                Assert(rotatedReconciled.Duids.Contains("RECONCILE_C", StringComparer.Ordinal), "Rotation reconciles RECONCILE_C from distributor.p12");
                Assert(rotatedReconciled.Duids.Contains("RECONCILE_E", StringComparer.Ordinal), "Rotation adds RECONCILE_E");
                AssertEqual(CertificateProfileStatus.Valid, rStore.EvaluateStatus("reconcile", "RECONCILE_B"),
                    "RECONCILE_B remains Valid after explicit rotation with stale metadata");
            }
            finally
            {
                TryDeleteDir(reconcileDir);
            }

            // 9. Re-review High #2: Future-dated author (NotBefore in future) and CA-as-leaf MUST be rejected by Save, Export, Import, and EvaluateStatus
            var futureAndCaDir = CreateTempDir();
            try
            {
                var fStore = new CertificateProfileStore(futureAndCaDir);
                var baseValid = await fStore.ProvisionOrExpandAsync(
                    "base_ok", oauth, "HeraldReg", ["FUTUREDUID1"], SamsungPrivilegeLevel.Public, certClient, caStore, http);
                string basePass = File.ReadAllText(fStore.GetKeystoreKeyPath("base_ok"), Encoding.UTF8).Trim();
                byte[] validDistBytes = File.ReadAllBytes(fStore.GetDistributorP12Path("base_ok"));

                // 9a. Future-dated author cert (NotBefore = +2 days)
                DateTimeOffset nowUtc = DateTimeOffset.UtcNow;
                using var fCaKey = RSA.Create(2048);
                var fCaReq = new CertificateRequest("CN=Future Test CA", fCaKey, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
                fCaReq.CertificateExtensions.Add(new X509BasicConstraintsExtension(true, false, 0, true));
                fCaReq.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.KeyCertSign, true));
                using var fCaCert = fCaReq.CreateSelfSigned(nowUtc.AddDays(-1), nowUtc.AddYears(2));
                using var fLeafKey = RSA.Create(2048);
                var fLeafReq = new CertificateRequest("CN=Future Author", fLeafKey, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
                fLeafReq.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, true));
                fLeafReq.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature, true));
                byte[] fSerial = RandomNumberGenerator.GetBytes(16); fSerial[0] &= 0x7F;
                using var fLeafSigned = fLeafReq.Create(fCaCert, nowUtc.AddDays(2), nowUtc.AddYears(1), fSerial);
                using var fLeafWithKey = fLeafSigned.CopyWithPrivateKey(fLeafKey);
                using var fCaPub = new X509Certificate2(fCaCert.RawData);
                byte[] futureAuthorP12 = new X509Certificate2Collection { fLeafWithKey, fCaPub }.Export(X509ContentType.Pkcs12, basePass)!;

                var futureMeta = baseValid with
                {
                    Name = "future_profile",
                    AuthorThumbprintSha256 = fLeafSigned.GetCertHashString(HashAlgorithmName.SHA256).ToUpperInvariant(),
                    AuthorNotBeforeUtc = nowUtc.AddDays(2),
                    AuthorNotAfterUtc = nowUtc.AddYears(1)
                };
                AssertThrows<InvalidDataException>(() => fStore.Save(futureMeta, futureAuthorP12, validDistBytes, basePass));

                string futureZip = Path.Combine(futureAndCaDir, "future.zip");
                CreateRawZip(futureZip, new Dictionary<string, byte[]>
                {
                    ["author.p12"] = futureAuthorP12,
                    ["distributor.p12"] = validDistBytes,
                    ["keystore.key"] = Encoding.UTF8.GetBytes(basePass),
                    ["profile.json"] = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(futureMeta, new JsonSerializerOptions { PropertyNamingPolicy = JsonNamingPolicy.CamelCase }))
                });
                AssertThrows<InvalidDataException>(() => fStore.ImportBackupZip(futureZip, overwrite: false));

                // Also verify on-disk future-dated author cannot Export or report Valid in EvaluateStatus
                string onDiskFutureDir = fStore.GetProfileDirectory("future_disk");
                Directory.CreateDirectory(onDiskFutureDir);
                File.WriteAllBytes(Path.Combine(onDiskFutureDir, "author.p12"), futureAuthorP12);
                File.WriteAllBytes(Path.Combine(onDiskFutureDir, "distributor.p12"), validDistBytes);
                File.WriteAllText(Path.Combine(onDiskFutureDir, "keystore.key"), basePass);
                var diskFutureMeta = futureMeta with { Name = "future_disk" };
                File.WriteAllText(Path.Combine(onDiskFutureDir, "profile.json"),
                    JsonSerializer.Serialize(diskFutureMeta, new JsonSerializerOptions { PropertyNamingPolicy = JsonNamingPolicy.CamelCase }));
                AssertEqual(CertificateProfileStatus.Expired, fStore.EvaluateStatus("future_disk", "FUTUREDUID1"),
                    "Future-dated author must NOT report Valid");
                AssertThrows<InvalidDataException>(() => fStore.ExportBackupZip("future_disk", Path.Combine(futureAndCaDir, "future-export.zip")));

                // 9b. CA certificate used as author leaf (BasicConstraints CA=true) MUST be rejected
                using var caLeafKey = RSA.Create(2048);
                var caLeafReq = new CertificateRequest("CN=CA As Leaf", caLeafKey, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
                caLeafReq.CertificateExtensions.Add(new X509BasicConstraintsExtension(true, false, 0, true));
                caLeafReq.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature | X509KeyUsageFlags.KeyCertSign, true));
                byte[] caLeafSerial = RandomNumberGenerator.GetBytes(16); caLeafSerial[0] &= 0x7F;
                using var caLeafSigned = caLeafReq.Create(fCaCert, nowUtc.AddDays(-1), nowUtc.AddYears(1), caLeafSerial);
                using var caLeafWithKey = caLeafSigned.CopyWithPrivateKey(caLeafKey);
                byte[] caAsLeafAuthorP12 = new X509Certificate2Collection { caLeafWithKey, fCaPub }.Export(X509ContentType.Pkcs12, basePass)!;

                var caLeafMeta = baseValid with
                {
                    Name = "ca_leaf_profile",
                    AuthorThumbprintSha256 = caLeafSigned.GetCertHashString(HashAlgorithmName.SHA256).ToUpperInvariant()
                };
                AssertThrows<InvalidDataException>(() => fStore.Save(caLeafMeta, caAsLeafAuthorP12, validDistBytes, basePass));
            }
            finally
            {
                TryDeleteDir(futureAndCaDir);
            }
        }
        finally
        {
            TryDeleteDir(dataDir);
        }
    }

    private static void VerifyPkcs12RoundTrip(
        byte[] p12Bytes,
        string passphrase,
        X509Certificate2 expectedLeaf,
        X509Certificate2 expectedCa)
    {
        // Wrong passphrase must fail
        AssertThrows<CryptographicException>(() =>
        {
            var bad = new X509Certificate2Collection();
            bad.Import(p12Bytes, "wrong-passphrase", X509KeyStorageFlags.EphemeralKeySet);
        });

        // Right passphrase yields 2-cert chain [leafWithKey, ca]
        var loaded = new X509Certificate2Collection();
        loaded.Import(p12Bytes, passphrase, X509KeyStorageFlags.EphemeralKeySet);
        try
        {
            AssertEqual(2, loaded.Count, "PKCS#12 cert count");
            var leaf = loaded.OfType<X509Certificate2>().Single(c => c.HasPrivateKey);
            var ca = loaded.OfType<X509Certificate2>().Single(c => !c.HasPrivateKey);

            AssertEqual(expectedLeaf.Thumbprint, leaf.Thumbprint, "PKCS#12 leaf thumbprint");
            AssertEqual(expectedCa.Thumbprint, ca.Thumbprint, "PKCS#12 CA thumbprint");

            // Confirm RSA private key works and matches public key
            using var rsaSigner = leaf.GetRSAPrivateKey();
            using var rsaVerifier = leaf.GetRSAPublicKey();
            Assert(rsaSigner is not null && rsaVerifier is not null, "PKCS#12 leaf exposes RSA key pair");
            var data = Encoding.UTF8.GetBytes("herald-tizen-cert-roundtrip");
            var sig = rsaSigner!.SignData(data, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
            Assert(rsaVerifier!.VerifyData(data, sig, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1), "RSA sign/verify");

            // Confirm leaf chains to included CA via custom root trust
            using var chain = new X509Chain();
            chain.ChainPolicy.RevocationMode = X509RevocationMode.NoCheck;
            chain.ChainPolicy.TrustMode = X509ChainTrustMode.CustomRootTrust;
            chain.ChainPolicy.CustomTrustStore.Add(ca);
            Assert(chain.Build(leaf), "Leaf certificate chains cleanly to included CA");
        }
        finally
        {
            foreach (var cert in loaded)
            {
                cert.Dispose();
            }
        }
    }

    private static Dictionary<string, string> ReadSubjectRdns(byte[] subjectDer)
    {
        var result = new Dictionary<string, string>(StringComparer.Ordinal);
        var reader = new AsnReader(subjectDer, AsnEncodingRules.DER);
        var nameSeq = reader.ReadSequence();
        while (nameSeq.HasData)
        {
            var rdnSet = nameSeq.ReadSetOf();
            while (rdnSet.HasData)
            {
                var atvSeq = rdnSet.ReadSequence();
                var oid = atvSeq.ReadObjectIdentifier();
                var valueTag = atvSeq.PeekTag();
                var value = atvSeq.ReadCharacterString((UniversalTagNumber)valueTag.TagValue);
                result[oid] = value;
            }
        }

        return result;
    }

    private static void CreateRawZip(string zipPath, Dictionary<string, byte[]> entries)
    {
        using var fs = File.Create(zipPath);
        using var archive = new ZipArchive(fs, ZipArchiveMode.Create, leaveOpen: false);
        foreach (var (name, bytes) in entries)
        {
            var entry = archive.CreateEntry(name);
            using var stream = entry.Open();
            stream.Write(bytes, 0, bytes.Length);
        }
    }

    private static string CreateTempDir()
    {
        var path = Path.Combine(Path.GetTempPath(), $"herald-cert-tests-{Guid.NewGuid():N}");
        Directory.CreateDirectory(path);
        return path;
    }

    private static void TryDeleteDir(string path)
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
            // Ignore cleanup errors.
        }
    }

    private static void Assert(bool condition, string message)
    {
        if (!condition)
        {
            throw new InvalidOperationException($"Assertion failed: {message}");
        }
    }

    private static void AssertEqual<T>(T expected, T actual, string message)
    {
        if (!EqualityComparer<T>.Default.Equals(expected, actual))
        {
            throw new InvalidOperationException($"Assertion failed ({message}): expected '{expected}', got '{actual}'.");
        }
    }

    private static TException AssertThrows<TException>(Action action) where TException : Exception
    {
        try
        {
            action();
        }
        catch (TException ex)
        {
            return ex;
        }
        catch (Exception ex)
        {
            throw new InvalidOperationException(
                $"Expected exception {typeof(TException).Name}, but got {ex.GetType().Name}: {ex.Message}", ex);
        }

        throw new InvalidOperationException($"Expected exception {typeof(TException).Name}, but none was thrown.");
    }

    private static async Task<TException> AssertThrowsAsync<TException>(Func<Task> action) where TException : Exception
    {
        try
        {
            await action().ConfigureAwait(false);
        }
        catch (TException ex)
        {
            return ex;
        }
        catch (Exception ex)
        {
            throw new InvalidOperationException(
                $"Expected exception {typeof(TException).Name}, but got {ex.GetType().Name}: {ex.Message}", ex);
        }

        throw new InvalidOperationException($"Expected exception {typeof(TException).Name}, but none was thrown.");
    }
}
