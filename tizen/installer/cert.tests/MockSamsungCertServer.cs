using System.IO.Compression;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;

namespace Herald.TizenInstaller.Cert.Tests;

/// <summary>
/// Loopback HTTP mock server emulating download.tizen.org extension_info.xml + nested CA zip/jar,
/// Samsung membership profile lookup, and svdca.samsungqbe.com /apis/v3/authors &amp; /distributors.
/// </summary>
public sealed class MockSamsungCertServer : IDisposable, IAsyncDisposable
{
    private readonly HttpListener _listener;
    private readonly CancellationTokenSource _cts = new();
    private readonly Task _serveTask;
    private readonly RSA _authorCaKey;
    private readonly RSA _publicCaKey;
    private readonly RSA _partnerCaKey;
    private readonly byte[] _extensionZipBytes;
    private readonly object _sync = new();

    private int _extensionInfoRequestCount;
    private int _extensionZipRequestCount;
    private int _authorRequestCount;
    private int _distributorRequestCount;
    private int _deviceProfileRequestCount;
    private int _profileRequestCount;
    private bool _disposed;

    public int Port { get; }
    public string BaseUrl => $"http://127.0.0.1:{Port}";

    public X509Certificate2 AuthorCaCert { get; }
    public X509Certificate2 PublicDistributorCaCert { get; }
    public X509Certificate2 PartnerDistributorCaCert { get; }

    public int ExtensionInfoRequestCount => Volatile.Read(ref _extensionInfoRequestCount);
    public int ExtensionZipRequestCount => Volatile.Read(ref _extensionZipRequestCount);
    public int AuthorRequestCount => Volatile.Read(ref _authorRequestCount);
    public int DistributorRequestCount => Volatile.Read(ref _distributorRequestCount);
    public int DeviceProfileRequestCount => Volatile.Read(ref _deviceProfileRequestCount);
    public int ProfileRequestCount => Volatile.Read(ref _profileRequestCount);

    public string? LastAuthorCsrPem { get; private set; }
    public string? LastDistributorCsrPem { get; private set; }
    public string? LastDeviceProfileCsrPem { get; private set; }
    public string? LastAuthorCsrFileName { get; private set; }
    public string? LastDistributorCsrFileName { get; private set; }
    public IReadOnlyDictionary<string, string>? LastAuthorFields { get; private set; }
    public IReadOnlyDictionary<string, string>? LastDistributorFields { get; private set; }

    public TimeSpan IssuedCertValidity { get; set; } = TimeSpan.FromDays(365);
    public TimeSpan IssuedCertNotBeforeOffset { get; set; } = TimeSpan.FromMinutes(-5);
    public TimeSpan PostDistributorSignDelay { get; set; } = TimeSpan.Zero;
    public string ProfileEmail { get; set; } = "profile-lookup@example.com";
    public (HttpStatusCode StatusCode, string Body, int? RetryAfterSeconds)? NextAuthorError { get; set; }
    public (HttpStatusCode StatusCode, string Body, int? RetryAfterSeconds)? NextDistributorError { get; set; }
    public (HttpStatusCode StatusCode, string Body, int? RetryAfterSeconds)? NextDeviceProfileError { get; set; }
    public string? OverrideRepositoryUrl { get; set; }
    public Func<string, Task>? OnRequestAsync { get; set; }

    public MockSamsungCertServer(bool strayCertAddonFirst = false)
    {
        _authorCaKey = RSA.Create(2048);
        _publicCaKey = RSA.Create(2048);
        _partnerCaKey = RSA.Create(2048);

        AuthorCaCert = CreateSelfSignedCa("CN=Mock Samsung VD Author CA, O=Mock Samsung", _authorCaKey);
        PublicDistributorCaCert = CreateSelfSignedCa("CN=Mock Samsung VD Public Distributor CA, O=Mock Samsung", _publicCaKey);
        PartnerDistributorCaCert = CreateSelfSignedCa("CN=Mock Samsung VD Partner Distributor CA, O=Mock Samsung", _partnerCaKey);

        _extensionZipBytes = strayCertAddonFirst
            ? BuildExtensionZipWithStrayAddonFirst(AuthorCaCert, PublicDistributorCaCert, PartnerDistributorCaCert)
            : BuildNestedExtensionZip(AuthorCaCert, PublicDistributorCaCert, PartnerDistributorCaCert);

        Port = AllocateFreePort();
        _listener = new HttpListener();
        _listener.Prefixes.Add($"{BaseUrl}/");
        _listener.Start();
        _serveTask = Task.Run(() => ServeLoopAsync(_cts.Token));
    }

    public SamsungCertEndpoints CreateEndpoints(string? oAuthRedirectUri = null, bool allowInsecureLoopback = true)
    {
        return new SamsungCertEndpoints(
            oAuthServiceId: SamsungCertEndpoints.DefaultOAuthServiceId,
            oAuthRedirectUri: oAuthRedirectUri ?? SamsungCertEndpoints.DefaultOAuthRedirectUri,
            oAuthAuthorizeBaseUrl: $"{BaseUrl}/mobile/account/check.do",
            profileInfoUrl: $"{BaseUrl}/membership/getProfileInfo.do",
            authorCertUrl: $"{BaseUrl}/apis/v3/authors",
            distributorCertUrl: $"{BaseUrl}/apis/v3/distributors",
            extensionInfoUrl: $"{BaseUrl}/extension_info.xml",
            allowInsecureLoopback: allowInsecureLoopback,
            deviceProfileUrl: $"{BaseUrl}/apis/v1/distributors");
    }

    public static int AllocateFreePort()
    {
        using var tcp = new TcpListener(IPAddress.Loopback, 0);
        tcp.Start();
        return ((IPEndPoint)tcp.LocalEndpoint).Port;
    }

    private async Task ServeLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            HttpListenerContext context;
            try
            {
                context = await _listener.GetContextAsync().ConfigureAwait(false);
            }
            catch when (ct.IsCancellationRequested)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }
            catch (HttpListenerException)
            {
                break;
            }

            try
            {
                await HandleRequestAsync(context).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                try
                {
                    await WriteBytesAsync(
                        context.Response,
                        HttpStatusCode.InternalServerError,
                        "application/json",
                        Encoding.UTF8.GetBytes(JsonSerializer.Serialize(new { error = "mock_server_error", message = ex.Message })))
                        .ConfigureAwait(false);
                }
                catch
                {
                    // Ignore secondary response write errors.
                }
            }
        }
    }

    private async Task HandleRequestAsync(HttpListenerContext context)
    {
        var path = context.Request.Url?.AbsolutePath ?? "/";
        var method = context.Request.HttpMethod.ToUpperInvariant();

        if (method == "GET" && path == "/extension_info.xml")
        {
            Interlocked.Increment(ref _extensionInfoRequestCount);
            var repoUrl = OverrideRepositoryUrl ?? $"{BaseUrl}/sdk/extensions/tizen-certificate-extension_2.0.75.zip";
            var xml =
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                "<extensions>\n" +
                "  <extension>\n" +
                "    <name>Unrelated Tool Extension</name>\n" +
                $"    <repository>{BaseUrl}/sdk/extensions/unrelated_1.0.0.zip</repository>\n" +
                "  </extension>\n" +
                "  <extension>\n" +
                "    <name>Samsung Certificate Extension</name>\n" +
                $"    <repository>{repoUrl}</repository>\n" +
                "  </extension>\n" +
                "</extensions>\n";

            await WriteBytesAsync(context.Response, HttpStatusCode.OK, "application/xml", Encoding.UTF8.GetBytes(xml))
                .ConfigureAwait(false);
            return;
        }

        if (method == "GET" && path == "/sdk/extensions/tizen-certificate-extension_2.0.75.zip")
        {
            Interlocked.Increment(ref _extensionZipRequestCount);
            await WriteBytesAsync(context.Response, HttpStatusCode.OK, "application/zip", _extensionZipBytes)
                .ConfigureAwait(false);
            return;
        }

        if (method == "POST" && path == "/membership/getProfileInfo.do")
        {
            Interlocked.Increment(ref _profileRequestCount);
            var json = JsonSerializer.Serialize(new { email = ProfileEmail });
            await WriteBytesAsync(context.Response, HttpStatusCode.OK, "application/json", Encoding.UTF8.GetBytes(json))
                .ConfigureAwait(false);
            return;
        }

        if (method == "POST" && path == "/apis/v3/authors")
        {
            await HandleAuthorCertAsync(context).ConfigureAwait(false);
            return;
        }

        if (method == "POST" && path == "/apis/v1/distributors")
        {
            if (OnRequestAsync is not null)
            {
                await OnRequestAsync(path).ConfigureAwait(false);
            }
            await HandleDeviceProfileAsync(context).ConfigureAwait(false);
            return;
        }

        if (method == "POST" && path == "/apis/v3/distributors")
        {
            if (OnRequestAsync is not null)
            {
                await OnRequestAsync(path).ConfigureAwait(false);
            }
            await HandleDistributorCertAsync(context).ConfigureAwait(false);
            return;
        }

        await WriteBytesAsync(
            context.Response,
            HttpStatusCode.NotFound,
            "application/json",
            Encoding.UTF8.GetBytes("{\"error\":\"not_found\"}"))
            .ConfigureAwait(false);
    }

    private async Task HandleAuthorCertAsync(HttpListenerContext context)
    {
        var forcedError = TakeNextAuthorError();
        if (forcedError.HasValue)
        {
            await WriteErrorAsync(context.Response, forcedError.Value).ConfigureAwait(false);
            return;
        }

        var form = await ParseMultipartAsync(context.Request).ConfigureAwait(false);
        if (!form.Fields.TryGetValue("access_token", out var token) || string.IsNullOrWhiteSpace(token) ||
            !form.Fields.TryGetValue("user_id", out var userId) || string.IsNullOrWhiteSpace(userId) ||
            !form.Fields.TryGetValue("platform", out var platform) || platform != "VD" ||
            !form.Files.TryGetValue("csr", out var csrFile))
        {
            await WriteBytesAsync(
                context.Response,
                HttpStatusCode.BadRequest,
                "application/json",
                Encoding.UTF8.GetBytes("{\"errorCode\":\"INVALID_AUTHOR_REQUEST\",\"message\":\"Missing required author form fields.\"}"))
                .ConfigureAwait(false);
            return;
        }

        var csrPem = Encoding.UTF8.GetString(csrFile.Content);
        var certPem = IssueLeafCertificateFromCsr(csrPem, AuthorCaCert, _authorCaKey, IssuedCertValidity, copySan: false);

        lock (_sync)
        {
            LastAuthorCsrPem = csrPem;
            LastAuthorCsrFileName = csrFile.FileName;
            LastAuthorFields = new Dictionary<string, string>(form.Fields, StringComparer.Ordinal);
        }

        Interlocked.Increment(ref _authorRequestCount);
        await WriteBytesAsync(context.Response, HttpStatusCode.OK, "application/x-pem-file", Encoding.UTF8.GetBytes(certPem))
            .ConfigureAwait(false);
    }

    private async Task HandleDistributorCertAsync(HttpListenerContext context)
    {
        var forcedError = TakeNextDistributorError();
        if (forcedError.HasValue)
        {
            await WriteErrorAsync(context.Response, forcedError.Value).ConfigureAwait(false);
            return;
        }

        var form = await ParseMultipartAsync(context.Request).ConfigureAwait(false);
        if (!form.Fields.TryGetValue("access_token", out var token) || string.IsNullOrWhiteSpace(token) ||
            !form.Fields.TryGetValue("user_id", out var userId) || string.IsNullOrWhiteSpace(userId) ||
            !form.Fields.TryGetValue("privilege_level", out var privilegeLevel) ||
            (privilegeLevel != "Public" && privilegeLevel != "Partner") ||
            !form.Fields.TryGetValue("developer_type", out var devType) || devType != "Individual" ||
            !form.Fields.TryGetValue("platform", out var platform) || platform != "VD" ||
            !form.Files.TryGetValue("csr", out var csrFile))
        {
            await WriteBytesAsync(
                context.Response,
                HttpStatusCode.BadRequest,
                "application/json",
                Encoding.UTF8.GetBytes("{\"errorCode\":\"INVALID_DISTRIBUTOR_REQUEST\",\"message\":\"Missing required distributor form fields.\"}"))
                .ConfigureAwait(false);
            return;
        }

        var csrPem = Encoding.UTF8.GetString(csrFile.Content);
        var issuerCert = privilegeLevel == "Partner" ? PartnerDistributorCaCert : PublicDistributorCaCert;
        var issuerKey = privilegeLevel == "Partner" ? _partnerCaKey : _publicCaKey;
        var certPem = IssueLeafCertificateFromCsr(csrPem, issuerCert, issuerKey, IssuedCertValidity, copySan: true, notBeforeOffset: IssuedCertNotBeforeOffset);
        if (PostDistributorSignDelay > TimeSpan.Zero)
        {
            await Task.Delay(PostDistributorSignDelay, _cts.Token).ConfigureAwait(false);
        }

        lock (_sync)
        {
            LastDistributorCsrPem = csrPem;
            LastDistributorCsrFileName = csrFile.FileName;
            LastDistributorFields = new Dictionary<string, string>(form.Fields, StringComparer.Ordinal);
        }

        Interlocked.Increment(ref _distributorRequestCount);
        await WriteBytesAsync(context.Response, HttpStatusCode.OK, "application/x-pem-file", Encoding.UTF8.GetBytes(certPem))
            .ConfigureAwait(false);
    }

    private async Task HandleDeviceProfileAsync(HttpListenerContext context)
    {
        var forcedError = TakeNextDeviceProfileError();
        if (forcedError.HasValue)
        {
            await WriteErrorAsync(context.Response, forcedError.Value).ConfigureAwait(false);
            return;
        }

        var form = await ParseMultipartAsync(context.Request).ConfigureAwait(false);
        if (!form.Fields.TryGetValue("access_token", out var token) || string.IsNullOrWhiteSpace(token) ||
            !form.Fields.TryGetValue("user_id", out var userId) || string.IsNullOrWhiteSpace(userId) ||
            !form.Fields.TryGetValue("privilege_level", out var privilegeLevel) ||
            (privilegeLevel != "Public" && privilegeLevel != "Partner") ||
            !form.Fields.TryGetValue("developer_type", out var devType) || devType != "Individual" ||
            !form.Fields.TryGetValue("platform", out var platform) || platform != "VD" ||
            !form.Files.TryGetValue("csr", out var csrFile))
        {
            await WriteBytesAsync(
                context.Response,
                HttpStatusCode.BadRequest,
                "application/json",
                Encoding.UTF8.GetBytes("{\"errorCode\":\"INVALID_DEVICE_PROFILE_REQUEST\",\"message\":\"Missing required device-profile form fields.\"}"))
                .ConfigureAwait(false);
            return;
        }

        var csrPem = Encoding.UTF8.GetString(csrFile.Content);
        var sanUris = SamsungCertClient.ReadCsrSanUris(csrPem);
        var duidXml = new StringBuilder();
        foreach (var uri in sanUris)
        {
            if (uri.StartsWith(SamsungCertClient.DeviceIdSanPrefix, StringComparison.Ordinal))
            {
                var duid = System.Security.SecurityElement.Escape(uri[SamsungCertClient.DeviceIdSanPrefix.Length..]);
                duidXml.AppendLine($"      <TestDevice>{duid}</TestDevice>");
            }
        }

        var xml =
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
            "<root>\n" +
            "  <Profile>\n" +
            $"    <Privilege>{privilegeLevel}</Privilege>\n" +
            "    <Devices>\n" +
            duidXml +
            "    </Devices>\n" +
            "    <Certificate>MOCK_DISTRIBUTOR_CERT_B64</Certificate>\n" +
            "  </Profile>\n" +
            "  <Signature>MOCK_SAMSUNG_SIGNATURE_B64</Signature>\n" +
            "</root>\n";

        lock (_sync)
        {
            LastDeviceProfileCsrPem = csrPem;
        }

        Interlocked.Increment(ref _deviceProfileRequestCount);
        await WriteBytesAsync(context.Response, HttpStatusCode.OK, "application/xml", Encoding.UTF8.GetBytes(xml))
            .ConfigureAwait(false);
    }

    private (HttpStatusCode StatusCode, string Body, int? RetryAfterSeconds)? TakeNextDeviceProfileError()
    {
        lock (_sync)
        {
            var err = NextDeviceProfileError;
            NextDeviceProfileError = null;
            return err;
        }
    }

    private (HttpStatusCode StatusCode, string Body, int? RetryAfterSeconds)? TakeNextAuthorError()
    {
        lock (_sync)
        {
            var err = NextAuthorError;
            NextAuthorError = null;
            return err;
        }
    }

    private (HttpStatusCode StatusCode, string Body, int? RetryAfterSeconds)? TakeNextDistributorError()
    {
        lock (_sync)
        {
            var err = NextDistributorError;
            NextDistributorError = null;
            return err;
        }
    }

    private static async Task WriteErrorAsync(
        HttpListenerResponse response,
        (HttpStatusCode StatusCode, string Body, int? RetryAfterSeconds) err)
    {
        if (err.RetryAfterSeconds.HasValue)
        {
            response.Headers["Retry-After"] = err.RetryAfterSeconds.Value.ToString();
        }

        await WriteBytesAsync(response, err.StatusCode, "application/json", Encoding.UTF8.GetBytes(err.Body))
            .ConfigureAwait(false);
    }

    private static X509Certificate2 CreateSelfSignedCa(string subjectName, RSA caKey)
    {
        var req = new CertificateRequest(subjectName, caKey, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        req.CertificateExtensions.Add(new X509BasicConstraintsExtension(true, false, 0, true));
        req.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.KeyCertSign | X509KeyUsageFlags.CrlSign, true));
        req.CertificateExtensions.Add(new X509SubjectKeyIdentifierExtension(req.PublicKey, false));

        var now = DateTimeOffset.UtcNow;
        using var created = req.CreateSelfSigned(now.AddDays(-1), now.AddYears(10));
        return new X509Certificate2(created.RawData);
    }

    private static string IssueLeafCertificateFromCsr(
        string csrPem,
        X509Certificate2 issuerCert,
        RSA issuerKey,
        TimeSpan validity,
        bool copySan,
        TimeSpan? notBeforeOffset = null)
    {
        var csr = CertificateRequest.LoadSigningRequestPem(
            csrPem,
            HashAlgorithmName.SHA512,
            CertificateRequestLoadOptions.UnsafeLoadCertificateExtensions,
            RSASignaturePadding.Pkcs1);

        var certReq = new CertificateRequest(csr.SubjectName, csr.PublicKey, HashAlgorithmName.SHA256);
        certReq.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, true));
        certReq.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature, true));
        certReq.CertificateExtensions.Add(new X509SubjectKeyIdentifierExtension(csr.PublicKey, false));

        if (copySan)
        {
            foreach (var ext in csr.CertificateExtensions)
            {
                if (ext.Oid?.Value == SamsungCertClient.SubjectAltNameOid)
                {
                    certReq.CertificateExtensions.Add(new X509Extension(ext.Oid, ext.RawData, ext.Critical));
                }
            }
        }

        var serial = RandomNumberGenerator.GetBytes(16);
        serial[0] &= 0x7F;
        if (serial[0] == 0)
        {
            serial[0] = 1;
        }

        var now = DateTimeOffset.UtcNow;
        var notBefore = now.Add(notBeforeOffset ?? TimeSpan.FromMinutes(-5));
        var notAfter = now.Add(validity);

        var generator = X509SignatureGenerator.CreateForRSA(issuerKey, RSASignaturePadding.Pkcs1);
        using var issued = certReq.Create(issuerCert.SubjectName, generator, notBefore, notAfter, serial);
        return issued.ExportCertificatePem();
    }

    private static byte[] BuildNestedExtensionZip(
        X509Certificate2 authorCa,
        X509Certificate2 publicCa,
        X509Certificate2 partnerCa)
    {
        return CreateZipBytes(new Dictionary<string, byte[]>
        {
            ["binary/cert-add-on_2.0.75_ubuntu-64.zip"] = BuildCertAddonZip(authorCa, publicCa, partnerCa)
        });
    }

    // No ubuntu-64 build, and an add-on with other CAs listed before the one under binary/.
    private static byte[] BuildExtensionZipWithStrayAddonFirst(
        X509Certificate2 authorCa,
        X509Certificate2 publicCa,
        X509Certificate2 partnerCa)
    {
        return CreateZipBytes(new Dictionary<string, byte[]>
        {
            ["old/cert-add-on_1.0.0_windows-64.zip"] = BuildCertAddonZip(partnerCa, authorCa, publicCa),
            ["binary/cert-add-on_2.0.75_windows-64.zip"] = BuildCertAddonZip(authorCa, publicCa, partnerCa)
        });
    }

    private static byte[] BuildCertAddonZip(
        X509Certificate2 authorCa,
        X509Certificate2 publicCa,
        X509Certificate2 partnerCa)
    {
        var jarBytes = CreateZipBytes(new Dictionary<string, byte[]>
        {
            [$"res/ca/{SamsungCaStore.AuthorCaFileName}"] = authorCa.RawData,
            [$"res/ca/{SamsungCaStore.PublicDistributorCaFileName}"] = Encoding.UTF8.GetBytes(publicCa.ExportCertificatePem()),
            [$"res/ca/{SamsungCaStore.PartnerDistributorCaFileName}"] = Encoding.UTF8.GetBytes(partnerCa.ExportCertificatePem())
        });

        return CreateZipBytes(new Dictionary<string, byte[]>
        {
            ["plugins/org.tizen.common.cert_2.0.75.20260101.jar"] = jarBytes
        });
    }

    private static byte[] CreateZipBytes(Dictionary<string, byte[]> files)
    {
        using var ms = new MemoryStream();
        using (var archive = new ZipArchive(ms, ZipArchiveMode.Create, leaveOpen: true))
        {
            foreach (var (path, payload) in files)
            {
                var entry = archive.CreateEntry(path, CompressionLevel.Fastest);
                using var stream = entry.Open();
                stream.Write(payload, 0, payload.Length);
            }
        }

        return ms.ToArray();
    }

    private sealed record MultipartForm(
        Dictionary<string, string> Fields,
        Dictionary<string, (string FileName, byte[] Content)> Files);

    private static async Task<MultipartForm> ParseMultipartAsync(HttpListenerRequest request)
    {
        var contentType = request.ContentType ?? string.Empty;
        const string marker = "boundary=";
        var idx = contentType.IndexOf(marker, StringComparison.OrdinalIgnoreCase);
        if (idx < 0)
        {
            throw new InvalidDataException("Missing multipart boundary.");
        }

        var boundary = contentType[(idx + marker.Length)..].Trim();
        var semi = boundary.IndexOf(';');
        if (semi >= 0)
        {
            boundary = boundary[..semi].Trim();
        }

        boundary = boundary.Trim('"');

        using var ms = new MemoryStream();
        await request.InputStream.CopyToAsync(ms).ConfigureAwait(false);
        var bodyBytes = ms.ToArray();
        var bodyText = Encoding.UTF8.GetString(bodyBytes);

        var fields = new Dictionary<string, string>(StringComparer.Ordinal);
        var files = new Dictionary<string, (string FileName, byte[] Content)>(StringComparer.Ordinal);

        var delimiter = "--" + boundary;
        var sections = bodyText.Split(delimiter, StringSplitOptions.None);
        foreach (var rawSection in sections)
        {
            if (string.IsNullOrEmpty(rawSection) || rawSection.StartsWith("--", StringComparison.Ordinal))
            {
                continue;
            }

            var section = rawSection;
            if (section.StartsWith("\r\n", StringComparison.Ordinal))
            {
                section = section[2..];
            }
            else if (section.StartsWith("\n", StringComparison.Ordinal))
            {
                section = section[1..];
            }

            if (section.EndsWith("\r\n", StringComparison.Ordinal))
            {
                section = section[..^2];
            }
            else if (section.EndsWith("\n", StringComparison.Ordinal))
            {
                section = section[..^1];
            }

            var headerSplit = section.IndexOf("\r\n\r\n", StringComparison.Ordinal);
            var sepLen = 4;
            if (headerSplit < 0)
            {
                headerSplit = section.IndexOf("\n\n", StringComparison.Ordinal);
                sepLen = 2;
            }

            if (headerSplit < 0)
            {
                continue;
            }

            var headerBlock = section[..headerSplit];
            var payload = section[(headerSplit + sepLen)..];

            string? name = null;
            string? fileName = null;
            foreach (var line in headerBlock.Split('\n'))
            {
                var trimmedLine = line.Trim();
                if (!trimmedLine.StartsWith("Content-Disposition:", StringComparison.OrdinalIgnoreCase))
                {
                    continue;
                }

                name = ExtractDispositionParam(trimmedLine, "name");
                fileName = ExtractDispositionParam(trimmedLine, "filename");
            }

            if (string.IsNullOrWhiteSpace(name))
            {
                continue;
            }

            if (fileName is not null)
            {
                files[name] = (fileName, Encoding.UTF8.GetBytes(payload));
            }
            else
            {
                fields[name] = payload;
            }
        }

        return new MultipartForm(fields, files);
    }

    private static string? ExtractDispositionParam(string header, string paramName)
    {
        var token = paramName + "=";
        var idx = header.IndexOf(token, StringComparison.OrdinalIgnoreCase);
        while (idx >= 0)
        {
            var beforeOk = idx == 0 || header[idx - 1] is ';' or ' ';
            if (beforeOk)
            {
                var start = idx + token.Length;
                if (start < header.Length && header[start] == '"')
                {
                    var end = header.IndexOf('"', start + 1);
                    return end > start ? header[(start + 1)..end] : null;
                }

                var semi = header.IndexOf(';', start);
                return semi < 0 ? header[start..].Trim() : header[start..semi].Trim();
            }

            idx = header.IndexOf(token, idx + 1, StringComparison.OrdinalIgnoreCase);
        }

        return null;
    }

    private static async Task WriteBytesAsync(
        HttpListenerResponse response,
        HttpStatusCode statusCode,
        string contentType,
        byte[] bytes)
    {
        response.StatusCode = (int)statusCode;
        response.ContentType = contentType;
        response.ContentLength64 = bytes.Length;
        await response.OutputStream.WriteAsync(bytes).ConfigureAwait(false);
        response.OutputStream.Close();
        response.Close();
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        _cts.Cancel();
        try
        {
            _listener.Stop();
            _listener.Close();
        }
        catch
        {
            // Ignore shutdown errors.
        }

        try
        {
            _serveTask.Wait(TimeSpan.FromSeconds(2));
        }
        catch
        {
            // Ignore background loop exit exceptions.
        }

        AuthorCaCert.Dispose();
        PublicDistributorCaCert.Dispose();
        PartnerDistributorCaCert.Dispose();
        _authorCaKey.Dispose();
        _publicCaKey.Dispose();
        _partnerCaKey.Dispose();
        _cts.Dispose();
    }

    public ValueTask DisposeAsync()
    {
        Dispose();
        return ValueTask.CompletedTask;
    }
}
