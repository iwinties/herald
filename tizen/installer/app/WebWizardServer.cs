using System.Collections.Concurrent;
using System.Globalization;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using Herald.TizenInstaller.Cert;
using Herald.TizenInstaller.Sdb;
using Herald.TizenInstaller.Signing;

namespace Herald.TizenInstaller.App;

public sealed record WebWizardOptions
{
    public string BindAddress { get; init; } = "127.0.0.1";
    public int Port { get; init; } = 8799;
    public required string DataDir { get; init; }
    public bool IngressMode { get; init; }
    public string LogLevel { get; init; } = "info";
    public IReadOnlyList<string>? IngressAllowedRemoteIps { get; init; }
    public string DefaultReleaseOwner { get; init; } = HeraldReleaseClient.DefaultOwner;
    public string DefaultReleaseRepo { get; init; } = HeraldReleaseClient.DefaultRepo;
    public SamsungCertEndpoints? CertEndpoints { get; init; }
    public string? ReleaseApiBaseUrl { get; init; }
    public bool AllowLoopbackReleaseHttp { get; init; }
    public int? OAuthLoopbackPortOverride { get; init; }
    public int DefaultRestPort { get; init; } = TvDiscovery.DefaultRestPort;
    public int DefaultHeraldPort { get; init; } = TvDiscovery.DefaultHeraldPort;
    public int DefaultSdbPort { get; init; } = SdbClient.DefaultPort;
    public TimeSpan HeraldProbeTimeout { get; init; } = TimeSpan.FromSeconds(8);
    public IReadOnlyList<string>? LocalLanIpsOverride { get; init; }
}

/// <summary>
/// Zero-dependency dual-mode HTTP server hosting the embedded Herald Tizen Installer Web Wizard
/// for standalone loopback desktop/Docker use (127.0.0.1:8799) and Home Assistant Ingress (0.0.0.0:8099).
/// </summary>
public sealed class WebWizardServer : IAsyncDisposable, IDisposable
{
    public const string WizardCsrfHeader = "X-Herald-Wizard";
    public const int MaxJsonBodyBytes = 256 * 1024;
    public const long MaxCertImportBytes = CertificateProfileStore.MaxBackupZipBytes;
    public const long MaxTpkUploadBytes = TizenPackageInspector.MaxUncompressedBytes;
    public const int MaxRetainedJobs = 64;
    private static readonly TimeSpan TerminalJobTtl = TimeSpan.FromMinutes(30);
    private static readonly TimeSpan DefaultCapturedTokenTtl = TimeSpan.FromMinutes(5);
    private static readonly TimeSpan MaxCapturedTokenTtl = TimeSpan.FromMinutes(10);

    private static readonly string[] DefaultIngressAllowedIps = ["172.30.32.2", "127.0.0.1", "::1"];

    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
        WriteIndented = false,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
        Converters = { new JsonStringEnumConverter() }
    };

    private readonly WebWizardOptions _options;
    private readonly CertificateProfileStore _profileStore;
    private readonly Func<SdbAuthKey> _sdbAuthKeyProvider;
    private readonly SamsungCertEndpoints _certEndpoints;
    private readonly SamsungOAuthFlow _oauthFlow;
    private readonly InstallerWorkflow _workflow;
    private readonly HashSet<IPAddress> _allowedIngressIps;
    private readonly ConcurrentDictionary<string, InstallJobState> _jobs = new(StringComparer.Ordinal);
    private readonly ConcurrentDictionary<string, string> _activeTvJobs = new(StringComparer.OrdinalIgnoreCase);
    private readonly ConcurrentDictionary<long, Task> _backgroundTasks = new();
    private readonly object _oauthLock = new();

    private long _nextBgTaskId;
    private HttpListener? _listener;
    private CancellationTokenSource? _cts;
    internal AutomaticUpdates Updates { get; }
    private Task? _updateLoop;
    private Task? _acceptLoop;
    private bool _disposed;

    // Transient, flow-scoped, expiring, single-use in-memory OAuth session (never persisted or echoed).
    private string? _oauthFlowId;
    private string _oauthState = "idle";
    private SamsungOAuthResult? _capturedOAuth;
    private DateTimeOffset? _capturedOAuthExpiresUtc;
    private string? _oauthError;
    private CancellationTokenSource? _oauthLoopbackCts;

    public int BoundPort { get; private set; }
    public string BaseUrl => _options.BindAddress is "0.0.0.0" or "*" or "+"
        ? $"http://127.0.0.1:{BoundPort}"
        : $"http://{_options.BindAddress}:{BoundPort}";

    // Visible to unit tests for verifying bounded retention.
    internal int RetainedJobCount => _jobs.Count;
    internal int ActiveBackgroundTaskCount => _backgroundTasks.Count;

    public WebWizardServer(WebWizardOptions options)
    {
        ArgumentNullException.ThrowIfNull(options);
        if (string.IsNullOrWhiteSpace(options.DataDir))
        {
            throw new ArgumentException("DataDir is required.", nameof(options));
        }

        string normalizedBind = options.BindAddress.Trim();
        if (!options.IngressMode && !IsLoopbackBindAddress(normalizedBind))
        {
            throw new ArgumentException(
                $"Standalone mode only permits IPv4 loopback or localhost bind addresses (127.0.0.1, localhost) to protect local Samsung signing certificates (got '{normalizedBind}'; note IPv6 literal prefixes such as ::1 are unsupported by .NET HttpListener on Linux). " +
                "Use Home Assistant Ingress (--ingress) or SSH port-forwarding for remote access.",
                nameof(options));
        }

        _options = options;
        _profileStore = new CertificateProfileStore(options.DataDir);
        _sdbAuthKeyProvider = SdbAuthKeyStore.CreateLazyProvider(options.DataDir);
        _certEndpoints = options.CertEndpoints ?? SamsungCertEndpoints.FromEnvironment();
        _oauthFlow = new SamsungOAuthFlow(_certEndpoints);
        _workflow = new InstallerWorkflow(
            _profileStore,
            releaseClientFactory: () => new HeraldReleaseClient(
                apiBaseUrl: _options.ReleaseApiBaseUrl,
                allowLoopbackHttp: _options.AllowLoopbackReleaseHttp));

        Updates = new AutomaticUpdates(options, _profileStore, _workflow, _activeTvJobs);
        _allowedIngressIps = new HashSet<IPAddress>();
        // A custom Supervisor network has another proxy address. It replaces the default list.
        string? ingressPeer = options.IngressMode ? Environment.GetEnvironmentVariable("HERALD_TIZEN_INGRESS_IP") : null;
        IEnumerable<string> rawIps = options.IngressAllowedRemoteIps ??
            (string.IsNullOrWhiteSpace(ingressPeer) ? DefaultIngressAllowedIps : IngressPeer(ingressPeer));
        foreach (string ipText in rawIps)
        {
            if (IPAddress.TryParse(ipText.Trim(), out IPAddress? parsed))
            {
                _allowedIngressIps.Add(NormalizeIp(parsed));
            }
        }
    }

    public void Start()
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        if (_listener is not null)
        {
            return;
        }

        int port = _options.Port == 0 ? AllocateFreeLoopbackPort() : _options.Port;
        if (port is < 1 or > 65535)
        {
            throw new ArgumentOutOfRangeException(nameof(_options.Port), "Port must be between 1 and 65535.");
        }

        string hostPrefix = _options.BindAddress.Trim() switch
        {
            "0.0.0.0" or "*" or "+" => "+",
            string other => other
        };

        var listener = new HttpListener();
        listener.Prefixes.Add($"http://{hostPrefix}:{port}/");
        listener.Start();

        _listener = listener;
        BoundPort = port;
        _cts = new CancellationTokenSource();
        _updateLoop = Updates.RunAsync(_cts.Token);
        _acceptLoop = Task.Run(() => AcceptLoopAsync(_cts.Token));
    }

    private async Task AcceptLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested && _listener is { IsListening: true })
        {
            HttpListenerContext context;
            try
            {
                context = await _listener.GetContextAsync().ConfigureAwait(false);
            }
            catch (Exception) when (ct.IsCancellationRequested)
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

            _ = Task.Run(() => HandleContextAsync(context, ct));
        }
    }

    private async Task HandleContextAsync(HttpListenerContext context, CancellationToken ct)
    {
        try
        {
            IPAddress? remoteAddr = context.Request.RemoteEndPoint?.Address;

            // 1. Enforce strict client IP policy:
            //    - Ingress mode: allow ONLY Supervisor proxy IP (172.30.32.2) / configured allowlist.
            //    - Standalone mode: allow ONLY loopback clients.
            if (_options.IngressMode)
            {
                if (!IsAllowedIngressClient(remoteAddr))
                {
                    await WriteJsonAsync(
                        context.Response,
                        403,
                        new { error = "Direct access is forbidden in Home Assistant Ingress mode." },
                        ct).ConfigureAwait(false);
                    return;
                }
            }
            else if (remoteAddr is null || !IPAddress.IsLoopback(NormalizeIp(remoteAddr)))
            {
                await WriteJsonAsync(
                    context.Response,
                    403,
                    new { error = "Standalone mode only accepts loopback requests." },
                    ct).ConfigureAwait(false);
                return;
            }

            string method = context.Request.HttpMethod.ToUpperInvariant();
            string path = NormalizePath(context.Request.Url?.AbsolutePath ?? "/");

            if (string.Equals(_options.LogLevel, "debug", StringComparison.OrdinalIgnoreCase))
            {
                Console.Error.WriteLine($"[herald-tizen-wizard] {method} {path}");
            }

            if (method == "OPTIONS")
            {
                context.Response.StatusCode = 204;
                context.Response.Close();
                return;
            }

            // 2. Enforce custom header CSRF protection on all state-changing/sensitive POST routes.
            if (method == "POST")
            {
                string? csrfHeader = context.Request.Headers[WizardCsrfHeader];
                if (!string.Equals(csrfHeader?.Trim(), "1", StringComparison.Ordinal))
                {
                    await WriteJsonAsync(
                        context.Response,
                        403,
                        new { error = $"Missing or invalid {WizardCsrfHeader}: 1 header." },
                        ct).ConfigureAwait(false);
                    return;
                }
            }

            if (path == "/api/auto-updates" && method is "GET" or "POST")
            {
                if (method == "POST")
                {
                    using var doc = await ReadRequiredJsonAsync(context.Request, ct).ConfigureAwait(false);
                    var root = doc.RootElement;
                    string tv = TryGetString(root, "tv") ?? throw new ArgumentException("Select a TV first.");
                    bool enabled = TryGetBool(root, "enabled") ?? throw new ArgumentException("Choose an update preference.");
                    try
                    {
                        await Updates.ConfigureAsync(tv, TryGetString(root, "profile") ?? "default", enabled, ct)
                            .ConfigureAwait(false);
                    }
                    catch (Exception ex) when (ex is not OperationCanceledException)
                    {
                        throw new ConflictException("Check the TV address, running Herald app, Developer Mode and signing profile. Check whether this TV is already enrolled.");
                    }
                }
                await WriteJsonAsync(context.Response, 200, new { updates = Updates.List(), disabled = Updates.DisabledTvs() }, ct).ConfigureAwait(false);
                return;
            }

            // 3. Static embedded zero-CDN frontend & read-only status routes.
            if (method == "GET")
            {
                if (path is "/" or "/index.html")
                {
                    await WriteEmbeddedAssetAsync(context.Response, "wwwroot/index.html", "text/html; charset=utf-8", isHtml: true, ct)
                        .ConfigureAwait(false);
                    return;
                }

                if (path == "/app.js")
                {
                    await WriteEmbeddedAssetAsync(context.Response, "wwwroot/app.js", "application/javascript; charset=utf-8", isHtml: false, ct)
                        .ConfigureAwait(false);
                    return;
                }

                if (path == "/style.css")
                {
                    await WriteEmbeddedAssetAsync(context.Response, "wwwroot/style.css", "text/css; charset=utf-8", isHtml: false, ct)
                        .ConfigureAwait(false);
                    return;
                }

                if (path == "/api/info")
                {
                    await HandleGetInfoAsync(context.Response, ct).ConfigureAwait(false);
                    return;
                }

                if (path == "/api/oauth/status")
                {
                    await HandleGetOAuthStatusAsync(context.Request, context.Response, ct).ConfigureAwait(false);
                    return;
                }

                if (path == "/api/certs")
                {
                    await HandleGetCertsAsync(context.Request, context.Response, ct).ConfigureAwait(false);
                    return;
                }

                if (path == "/api/certs/export")
                {
                    context.Response.Headers["Allow"] = "POST";
                    await WriteJsonAsync(
                        context.Response,
                        405,
                        new { error = "Certificate backup export requires POST with X-Herald-Wizard: 1." },
                        ct).ConfigureAwait(false);
                    return;
                }

                if (path.StartsWith("/api/jobs/", StringComparison.Ordinal))
                {
                    string jobId = Uri.UnescapeDataString(path["/api/jobs/".Length..]);
                    await HandleGetJobAsync(jobId, context.Response, ct).ConfigureAwait(false);
                    return;
                }
            }
            else if (method == "POST")
            {
                if (path == "/api/scan")
                {
                    await HandleScanAsync(context.Request, context.Response, ct).ConfigureAwait(false);
                    return;
                }

                if (path == "/api/probe")
                {
                    await HandleProbeAsync(context.Request, context.Response, ct).ConfigureAwait(false);
                    return;
                }

                if (path == "/api/oauth/start")
                {
                    await HandleOAuthStartAsync(context.Request, context.Response, ct).ConfigureAwait(false);
                    return;
                }

                if (path == "/api/oauth/complete")
                {
                    await HandleOAuthCompleteAsync(context.Request, context.Response, ct).ConfigureAwait(false);
                    return;
                }

                if (path == "/api/certs/export")
                {
                    await HandleExportCertAsync(context.Request, context.Response, ct).ConfigureAwait(false);
                    return;
                }

                if (path == "/api/certs/import")
                {
                    await HandleImportCertAsync(context.Request, context.Response, ct).ConfigureAwait(false);
                    return;
                }

                if (path == "/api/install")
                {
                    await HandleInstallAsync(context.Request, context.Response, ct).ConfigureAwait(false);
                    return;
                }

                if (path == "/api/tv/launch")
                {
                    await HandleLaunchAsync(context.Request, context.Response, ct).ConfigureAwait(false);
                    return;
                }

                if (path == "/api/tv/uninstall")
                {
                    await HandleUninstallAsync(context.Request, context.Response, ct).ConfigureAwait(false);
                    return;
                }
            }

            await WriteJsonAsync(context.Response, 404, new { error = $"Route not found: {method} {path}" }, ct)
                .ConfigureAwait(false);
        }
        catch (PayloadTooLargeException ex)
        {
            await TryWriteErrorAsync(context.Response, 413, ex.Message, ct).ConfigureAwait(false);
        }
        catch (AuthorRotationRequiredException ex)
        {
            await WriteJsonAsync(context.Response, 409, new { error = ex.Message, code = "author_rotation_required" }, ct)
                .ConfigureAwait(false);
        }
        catch (ConflictException ex)
        {
            await TryWriteErrorAsync(context.Response, 409, ex.Message, ct).ConfigureAwait(false);
        }
        catch (BareCallbackUrlException ex)
        {
            await WriteJsonAsync(context.Response, 400, new { error = ex.Message, code = "bare_callback_url" }, ct)
                .ConfigureAwait(false);
        }
        catch (Exception ex) when (ex is ArgumentException or FormatException or JsonException or InvalidDataException)
        {
            await TryWriteErrorAsync(context.Response, 400, ex.Message, ct).ConfigureAwait(false);
        }
        catch (FileNotFoundException ex)
        {
            await TryWriteErrorAsync(context.Response, 404, ex.Message, ct).ConfigureAwait(false);
        }
        catch (IOException ex)
        {
            await TryWriteErrorAsync(context.Response, 409, ex.Message, ct).ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            await TryWriteErrorAsync(context.Response, 500, ex.Message, ct).ConfigureAwait(false);
        }
    }

    private Task HandleGetInfoAsync(HttpListenerResponse response, CancellationToken ct)
    {
        IReadOnlyList<string> hostIps = _options.LocalLanIpsOverride ?? TvDiscovery.GetLocalLanAddresses();
        return WriteJsonAsync(response, 200, new
        {
            appVersion = CliCommandRouter.AppVersion,
            mode = _options.IngressMode ? "ha_ingress" : "standalone",
            ingressMode = _options.IngressMode,
            logLevel = _options.LogLevel,
            hostIps,
            defaultRepo = $"{_options.DefaultReleaseOwner}/{_options.DefaultReleaseRepo}",
            authorizeUrl = _oauthFlow.BuildAuthorizeUrl(),
            loopbackOAuthSupported = !_options.IngressMode,
            defaultAppId = CliCommandRouter.DefaultAppId,
            defaultPackageId = CliCommandRouter.DefaultPackageId
        }, ct);
    }

    private async Task HandleScanAsync(HttpListenerRequest request, HttpListenerResponse response, CancellationToken ct)
    {
        double timeoutSec = 4.0;
        int restPort = _options.DefaultRestPort;
        int heraldPort = _options.DefaultHeraldPort;
        int sdbPort = _options.DefaultSdbPort;
        string? requiredApi = null;

        if (request.HasEntityBody)
        {
            using JsonDocument? doc = await ReadOptionalJsonAsync(request, ct).ConfigureAwait(false);
            if (doc is not null && doc.RootElement.ValueKind == JsonValueKind.Object)
            {
                if (doc.RootElement.TryGetProperty("timeoutSeconds", out JsonElement tEl) && tEl.TryGetDouble(out double tVal))
                {
                    timeoutSec = Math.Clamp(tVal, 1.0, 20.0);
                }
                restPort = ReadOptionalPort(doc.RootElement, "restPort", restPort, request);
                heraldPort = ReadOptionalPort(doc.RootElement, "heraldPort", heraldPort, request);
                sdbPort = ReadOptionalPort(doc.RootElement, "sdbPort", sdbPort, request);
                requiredApi = TryGetString(doc.RootElement, "requiredApiVersion");
            }
        }
        else
        {
            restPort = ParseOptionalPort(GetSingleRawQueryParam(request.Url?.Query, "restPort"), "restPort", restPort);
            heraldPort = ParseOptionalPort(GetSingleRawQueryParam(request.Url?.Query, "heraldPort"), "heraldPort", heraldPort);
            sdbPort = ParseOptionalPort(GetSingleRawQueryParam(request.Url?.Query, "sdbPort"), "sdbPort", sdbPort);
        }

        IReadOnlyList<string> hostIps = _options.LocalLanIpsOverride ?? TvDiscovery.GetLocalLanAddresses();
        IReadOnlyList<DiscoveredTv> tvs = await TvDiscovery.ScanAsync(
            TimeSpan.FromSeconds(timeoutSec),
            restPort,
            heraldPort,
            sdbPort,
            probeSdb: false,
            requiredApiVersion: requiredApi,
            ct: ct,
            sdbAuthKeyProvider: _sdbAuthKeyProvider).ConfigureAwait(false);

        await WriteJsonAsync(response, 200, new { hostIps, tvs }, ct).ConfigureAwait(false);
    }

    private async Task HandleProbeAsync(HttpListenerRequest request, HttpListenerResponse response, CancellationToken ct)
    {
        using JsonDocument doc = await ReadRequiredJsonAsync(request, ct).ConfigureAwait(false);
        JsonElement root = doc.RootElement;
        string ip = TryGetString(root, "ip") ?? throw new ArgumentException("Missing required 'ip' field.");
        bool probeSdb = TryGetBool(root, "probeSdb") ?? true;
        int restPort = ReadOptionalPort(root, "restPort", _options.DefaultRestPort, request);
        int heraldPort = ReadOptionalPort(root, "heraldPort", _options.DefaultHeraldPort, request);
        int sdbPort = ReadOptionalPort(root, "sdbPort", _options.DefaultSdbPort, request);
        string? requiredApi = TryGetString(root, "requiredApiVersion");

        IReadOnlyList<string> hostIps = _options.LocalLanIpsOverride ?? TvDiscovery.GetLocalLanAddresses();
        DiscoveredTv tv = await TvDiscovery.ProbeHostAsync(
            ip,
            restPort,
            heraldPort,
            sdbPort,
            probeSdb,
            hostIps,
            requiredApi,
            ct,
            _sdbAuthKeyProvider).ConfigureAwait(false);

        await WriteJsonAsync(response, 200, new { hostIps, tv }, ct).ConfigureAwait(false);
    }

    private async Task HandleOAuthStartAsync(HttpListenerRequest request, HttpListenerResponse response, CancellationToken ct)
    {
        string requestedMode = _options.IngressMode ? "manual" : "loopback";
        string? fallbackEmail = null;

        if (request.HasEntityBody)
        {
            using JsonDocument? doc = await ReadOptionalJsonAsync(request, ct).ConfigureAwait(false);
            if (doc is not null && doc.RootElement.ValueKind == JsonValueKind.Object)
            {
                string? mode = TryGetString(doc.RootElement, "mode");
                if (!string.IsNullOrWhiteSpace(mode))
                {
                    requestedMode = mode.Trim().ToLowerInvariant();
                }
                fallbackEmail = TryGetString(doc.RootElement, "email");
            }
        }

        string authorizeUrl = _oauthFlow.BuildAuthorizeUrl();
        bool startLoopback = requestedMode == "loopback";
        string flowId = Guid.NewGuid().ToString("N");

        CancelExistingOAuthLoopback();
        lock (_oauthLock)
        {
            _oauthFlowId = flowId;
            _capturedOAuth = null;
            _capturedOAuthExpiresUtc = null;
            _oauthError = null;
            _oauthState = startLoopback ? "waiting" : "manual_ready";
        }

        bool loopbackConfirmed = false;
        if (startLoopback)
        {
            var loopCts = CancellationTokenSource.CreateLinkedTokenSource(_cts?.Token ?? CancellationToken.None);
            var listeningReady = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);

            lock (_oauthLock)
            {
                _oauthLoopbackCts = loopCts;
            }

            TrackBackgroundTask(async () =>
            {
                try
                {
                    SamsungOAuthResult result = await _oauthFlow.WaitForLoopbackCallbackAsync(
                        TimeSpan.FromMinutes(5),
                        overridePort: _options.OAuthLoopbackPortOverride,
                        fallbackEmail: fallbackEmail,
                        onListening: _ => listeningReady.TrySetResult(true),
                        ct: loopCts.Token).ConfigureAwait(false);

                    DateTimeOffset expiresUtc = ComputeCapturedTokenExpiryUtc(result);
                    lock (_oauthLock)
                    {
                        if (string.Equals(_oauthFlowId, flowId, StringComparison.Ordinal))
                        {
                            _capturedOAuth = result;
                            _capturedOAuthExpiresUtc = expiresUtc;
                            _oauthState = "captured";
                            _oauthError = null;
                        }
                    }
                }
                catch (OperationCanceledException)
                {
                    listeningReady.TrySetResult(false);
                }
                catch (Exception ex)
                {
                    bool boundYet = listeningReady.Task.IsCompleted && listeningReady.Task.Result;
                    lock (_oauthLock)
                    {
                        if (string.Equals(_oauthFlowId, flowId, StringComparison.Ordinal))
                        {
                            if (_options.IngressMode && !boundYet)
                            {
                                // Best-effort loopback bind in Ingress mode: keep manual paste ready if port 4794 is busy.
                                _oauthState = "manual_ready";
                                _oauthError = null;
                            }
                            else
                            {
                                _oauthState = "error";
                                _oauthError = ex.Message;
                            }
                        }
                    }

                    listeningReady.TrySetResult(false);
                }
            });

            await Task.WhenAny(listeningReady.Task, Task.Delay(1500, ct)).ConfigureAwait(false);
            loopbackConfirmed = listeningReady.Task.IsCompleted && listeningReady.Task.Result;
        }

        var snap = GetOAuthStateSnapshot(flowId);
        bool listening = startLoopback && loopbackConfirmed && snap.State == "waiting";
        await WriteJsonAsync(response, 200, new
        {
            flowId,
            state = snap.State,
            mode = listening ? "loopback" : "manual",
            authorizeUrl,
            loopbackListening = listening
        }, ct).ConfigureAwait(false);
    }

    private Task HandleGetOAuthStatusAsync(HttpListenerRequest request, HttpListenerResponse response, CancellationToken ct)
    {
        string? requestedFlowId = GetQueryParam(request, "flowId");
        var snap = GetOAuthStateSnapshot(requestedFlowId);
        return WriteJsonAsync(response, 200, new
        {
            flowId = snap.FlowId,
            state = snap.State,
            hasToken = snap.HasToken,
            userId = snap.UserId,
            email = snap.Email,
            error = snap.Error,
            authorizeUrl = _oauthFlow.BuildAuthorizeUrl()
        }, ct);
    }

    private async Task HandleOAuthCompleteAsync(HttpListenerRequest request, HttpListenerResponse response, CancellationToken ct)
    {
        using JsonDocument doc = await ReadRequiredJsonAsync(request, ct).ConfigureAwait(false);
        JsonElement root = doc.RootElement;

        string profileName = TryGetString(root, "profile") ?? "default";
        string authorName = TryGetString(root, "authorName") ?? "Herald";
        string? fallbackEmail = TryGetString(root, "email");
        string? callbackInput = TryGetString(root, "callbackInput");
        string? requestedFlowId = TryGetString(root, "flowId");
        bool useCaptured = TryGetBool(root, "useCaptured") ?? string.IsNullOrWhiteSpace(callbackInput);
        bool allowAuthorRotation = TryGetBool(root, "allowAuthorRotation") ?? false;
        string? tvIp = TryGetString(root, "tvIp");
        int sdbPort = ReadOptionalPort(root, "sdbPort", _options.DefaultSdbPort, request);

        string privilegeRaw = TryGetString(root, "privilege") ?? "public";
        SamsungPrivilegeLevel privilege = privilegeRaw.Equals("partner", StringComparison.OrdinalIgnoreCase)
            ? SamsungPrivilegeLevel.Partner
            : SamsungPrivilegeLevel.Public;

        var targetDuids = new List<string>();
        if (root.TryGetProperty("duids", out JsonElement duidsEl) && duidsEl.ValueKind == JsonValueKind.Array)
        {
            foreach (JsonElement item in duidsEl.EnumerateArray())
            {
                if (item.ValueKind == JsonValueKind.String && !string.IsNullOrWhiteSpace(item.GetString()))
                {
                    targetDuids.Add(item.GetString()!.Trim());
                }
            }
        }

        string? singleDuid = TryGetString(root, "duid");
        if (!string.IsNullOrWhiteSpace(singleDuid))
        {
            singleDuid = singleDuid.Trim();
            targetDuids.Add(singleDuid);
        }

        if (!string.IsNullOrWhiteSpace(tvIp))
        {
            // When tvIp is supplied, always query live SDB DUID so a stale client-side DUID
            // from an earlier TV selection cannot be silently paired with a new TV IP (L1).
            await using var sdb = new SdbClient(tvIp.Trim(), sdbPort, authKeyProvider: _sdbAuthKeyProvider);
            await sdb.ConnectAsync(ct).ConfigureAwait(false);
            string liveDuid = await sdb.GetDuidAsync(ct).ConfigureAwait(false);

            if (!string.IsNullOrWhiteSpace(singleDuid) &&
                !string.Equals(singleDuid, liveDuid, StringComparison.Ordinal))
            {
                throw new ArgumentException(
                    $"Supplied DUID '{singleDuid}' does not match the TV at {tvIp.Trim()} (reported '{liveDuid}'). Re-check the TV first.");
            }

            if (!targetDuids.Contains(liveDuid, StringComparer.Ordinal))
            {
                targetDuids.Add(liveDuid);
            }
        }

        if (targetDuids.Count == 0)
        {
            throw new ArgumentException("At least one TV DUID (or reachable tvIp) is required to provision a Samsung certificate.");
        }

        // Ask before the captured sign-in is used up, so the answer can use the same one.
        if (!allowAuthorRotation && _profileStore.NeedsAuthorRotation(profileName))
        {
            throw new AuthorRotationRequiredException(
                $"The author certificate of profile '{profileName}' has expired or cannot be read. " +
                "Import your backup ZIP, or confirm a new author certificate.");
        }

        SamsungOAuthResult? oauthResult;
        if (!string.IsNullOrWhiteSpace(callbackInput))
        {
            oauthResult = SamsungOAuthFlow.ParseCallbackInput(callbackInput, fallbackEmail);
        }
        else if (useCaptured)
        {
            // Single-use consumption with strict flowId & expiry validation.
            oauthResult = ConsumeCapturedOAuth(requestedFlowId);
        }
        else
        {
            oauthResult = null;
        }

        if (oauthResult is null)
        {
            throw new ArgumentException("No valid unexpired Samsung OAuth callback was provided or captured.");
        }

        using var http = SamsungCertEndpoints.CreateSafeHttpClient(TimeSpan.FromSeconds(45));
        string? resolvedEmail = string.IsNullOrWhiteSpace(oauthResult.Email) ? fallbackEmail : oauthResult.Email;
        if (string.IsNullOrWhiteSpace(resolvedEmail))
        {
            resolvedEmail = await _oauthFlow.TryFetchProfileEmailAsync(
                oauthResult.AccessToken,
                oauthResult.UserId,
                http,
                ct).ConfigureAwait(false);
        }

        var caStore = new SamsungCaStore(_certEndpoints);
        var certClient = new SamsungCertClient(http, _certEndpoints);
        CertificateProfileMetadata meta = await _profileStore.ProvisionOrExpandAsync(
            profileName,
            oauthResult,
            authorName,
            targetDuids,
            privilege,
            certClient,
            caStore,
            http,
            fallbackEmail: resolvedEmail,
            ct: ct,
            allowAuthorRotation: allowAuthorRotation).ConfigureAwait(false);

        // Scope OAuth state cleanup strictly to the completing flow (regardless of captured vs manual paste)
        // so finishing an older flow never clears a newer flow, while a matching manual fallback closes the listener.
        string? completingFlowId = requestedFlowId?.Trim();
        CancellationTokenSource? toCancel = null;
        lock (_oauthLock)
        {
            if (!string.IsNullOrWhiteSpace(completingFlowId) &&
                string.Equals(_oauthFlowId, completingFlowId, StringComparison.Ordinal))
            {
                toCancel = _oauthLoopbackCts;
                _oauthLoopbackCts = null;
                _capturedOAuth = null;
                _capturedOAuthExpiresUtc = null;
                _oauthError = null;
                _oauthState = "completed";
            }
        }
        if (toCancel is not null)
        {
            try { toCancel.Cancel(); } catch { }
            toCancel.Dispose();
        }

        CertificateProfileStatus status = _profileStore.EvaluateStatus(meta, targetDuids[0]);
        await WriteJsonAsync(response, 200, new
        {
            profile = meta,
            status = status.ToString()
        }, ct).ConfigureAwait(false);
    }

    private Task HandleGetCertsAsync(HttpListenerRequest request, HttpListenerResponse response, CancellationToken ct)
    {
        string? duid = GetQueryParam(request, "duid");
        IReadOnlyList<CertificateProfileMetadata> all = _profileStore.List();
        var items = all.Select(p => new
        {
            profile = p,
            status = _profileStore.EvaluateStatus(p, duid).ToString()
        }).ToArray();

        return WriteJsonAsync(response, 200, new { profiles = items }, ct);
    }

    private async Task HandleExportCertAsync(HttpListenerRequest request, HttpListenerResponse response, CancellationToken ct)
    {
        string? profileParam = GetQueryParam(request, "profile");
        if (string.IsNullOrWhiteSpace(profileParam) && request.HasEntityBody)
        {
            using JsonDocument? doc = await ReadOptionalJsonAsync(request, ct).ConfigureAwait(false);
            if (doc is not null)
            {
                profileParam = TryGetString(doc.RootElement, "profile");
            }
        }

        string profileName = CertificateProfileStore.ValidateProfileName(profileParam ?? "default");
        string tempDir = InstallerWorkflow.CreatePrivateTempDirectory();
        try
        {
            string zipPath = Path.Combine(tempDir, $"herald-tizen-cert-{profileName}.zip");
            _profileStore.ExportBackupZip(profileName, zipPath);
            byte[] zipBytes = await File.ReadAllBytesAsync(zipPath, ct).ConfigureAwait(false);

            response.StatusCode = 200;
            response.ContentType = "application/zip";
            response.Headers["Cache-Control"] = "no-store";
            response.Headers["X-Content-Type-Options"] = "nosniff";
            response.Headers["Content-Disposition"] = $"attachment; filename=\"herald-tizen-cert-{profileName}.zip\"";
            response.ContentLength64 = zipBytes.Length;
            await response.OutputStream.WriteAsync(zipBytes, ct).ConfigureAwait(false);
            response.OutputStream.Close();
            response.Close();
        }
        finally
        {
            InstallerWorkflow.TryDeleteDirectory(tempDir);
        }
    }

    private async Task HandleImportCertAsync(HttpListenerRequest request, HttpListenerResponse response, CancellationToken ct)
    {
        bool overwrite = string.Equals(GetQueryParam(request, "overwrite"), "true", StringComparison.OrdinalIgnoreCase);
        byte[] rawBody = await ReadBoundedBytesAsync(request.InputStream, MaxCertImportBytes, "certificate backup zip", ct)
            .ConfigureAwait(false);

        byte[] zipBytes = ExtractUploadedPayload(request.ContentType, rawBody, out Dictionary<string, string> fields);
        if (fields.TryGetValue("overwrite", out string? ov) && ov.Equals("true", StringComparison.OrdinalIgnoreCase))
        {
            overwrite = true;
        }

        string tempDir = InstallerWorkflow.CreatePrivateTempDirectory();
        try
        {
            string tempZip = Path.Combine(tempDir, "import.zip");
            await File.WriteAllBytesAsync(tempZip, zipBytes, ct).ConfigureAwait(false);
            CertificateProfileMetadata meta = _profileStore.ImportBackupZip(tempZip, overwrite);
            CertificateProfileStatus status = _profileStore.EvaluateStatus(meta);
            await WriteJsonAsync(response, 200, new { profile = meta, status = status.ToString() }, ct)
                .ConfigureAwait(false);
        }
        finally
        {
            InstallerWorkflow.TryDeleteDirectory(tempDir);
        }
    }

    private async Task HandleInstallAsync(HttpListenerRequest request, HttpListenerResponse response, CancellationToken ct)
    {
        string contentType = request.ContentType ?? string.Empty;
        string? tvIp;
        string profileName = "default";
        string owner = _options.DefaultReleaseOwner;
        string repo = _options.DefaultReleaseRepo;
        string? tag = null;
        string? expectedSha256 = null;
        bool noLaunch = false;
        bool reinstallOnMismatch = false;
        bool autoUpdates = false;
        bool enableBootstrap = false;
        string? bootstrapClient = null;
        int sdbPort = _options.DefaultSdbPort;
        int restPort = _options.DefaultRestPort;
        int heraldPort = _options.DefaultHeraldPort;
        string? uploadedTempDir = null;
        string? uploadedTpkPath = null;

        try
        {
            // Collect ALL raw 'sha256' query parameters up front (for BOTH JSON and upload installs)
            // so bare (&sha256), empty (&sha256=), duplicate (&sha256=A&sha256=B), or ambiguous digests always return 400.
            List<string> queryShaValues = GetAllRawQueryParams(request.Url?.Query, "sha256");
            if (queryShaValues.Count > 1)
            {
                throw new ArgumentException("Duplicate 'sha256' query parameters are not permitted.");
            }
            string? validatedQuerySha = queryShaValues.Count == 1
                ? InstallerWorkflow.NormalizeSha256Hex(queryShaValues[0])
                : null;

            if (contentType.StartsWith("application/json", StringComparison.OrdinalIgnoreCase) ||
                string.IsNullOrWhiteSpace(contentType))
            {
                using JsonDocument doc = await ReadRequiredJsonAsync(request, ct).ConfigureAwait(false);
                JsonElement root = doc.RootElement;
                tvIp = TryGetString(root, "tvIp") ?? TryGetString(root, "ip");
                profileName = TryGetString(root, "profile") ?? profileName;
                string? repoOverride = TryGetString(root, "repo");
                if (!string.IsNullOrWhiteSpace(repoOverride))
                {
                    (owner, repo) = CliCommandRouter.ParseOwnerRepo(repoOverride);
                }
                tag = TryGetString(root, "tag");

                int jsonShaPropCount = 0;
                JsonElement jsonShaEl = default;
                if (root.ValueKind == JsonValueKind.Object)
                {
                    foreach (JsonProperty prop in root.EnumerateObject())
                    {
                        if (string.Equals(prop.Name, "sha256", StringComparison.OrdinalIgnoreCase))
                        {
                            jsonShaPropCount++;
                            jsonShaEl = prop.Value;
                        }
                    }
                }
                if (jsonShaPropCount > 1)
                {
                    throw new ArgumentException("Duplicate 'sha256' properties in JSON body are not permitted.");
                }
                if (jsonShaPropCount == 1)
                {
                    if (validatedQuerySha is not null)
                    {
                        throw new ArgumentException("Ambiguous 'sha256': specified in both JSON body and query string.");
                    }
                    if (jsonShaEl.ValueKind != JsonValueKind.String)
                    {
                        throw new ArgumentException("'sha256' must be a 64-character hexadecimal string (omit the field if not verifying a specific digest).");
                    }
                    expectedSha256 = InstallerWorkflow.NormalizeSha256Hex(jsonShaEl.GetString() ?? string.Empty);
                }
                else
                {
                    expectedSha256 = validatedQuerySha;
                }
                autoUpdates = !root.TryGetProperty("autoUpdates", out var choice) || choice.ValueKind switch
                {
                    JsonValueKind.True => true,
                    JsonValueKind.False => false,
                    _ => throw new ArgumentException("autoUpdates must be a boolean.")
                };
                noLaunch = TryGetBool(root, "noLaunch") ?? false;
                reinstallOnMismatch = TryGetBool(root, "reinstallOnAuthorMismatch") ?? false;
                enableBootstrap = TryGetBool(root, "bootstrap") ?? false;
                bootstrapClient = TryGetString(root, "bootstrapClient");
                sdbPort = ReadOptionalPort(root, "sdbPort", sdbPort, request);
                restPort = ReadOptionalPort(root, "restPort", restPort, request);
                heraldPort = ReadOptionalPort(root, "heraldPort", heraldPort, request);
            }
            else
            {
                byte[] rawBody = await ReadBoundedBytesAsync(request.InputStream, MaxTpkUploadBytes, "package upload", ct)
                    .ConfigureAwait(false);
                byte[] packageBytes = ExtractUploadedPayload(contentType, rawBody, out Dictionary<string, string> fields);
                if (packageBytes.Length == 0)
                {
                    throw new ArgumentException("Uploaded .tpk/.wgt payload is empty.");
                }

                string? GetParam(string key) =>
                    fields.TryGetValue(key, out string? v) && !string.IsNullOrWhiteSpace(v)
                        ? v
                        : GetQueryParam(request, key);

                tvIp = GetParam("tvIp") ?? GetParam("ip");
                profileName = GetParam("profile") ?? profileName;
                bool hasFormSha = fields.TryGetValue("sha256", out string? fieldSha);
                if (hasFormSha && validatedQuerySha is not null)
                {
                    throw new ArgumentException("Ambiguous 'sha256': specified in both multipart form field and query string.");
                }
                if (hasFormSha)
                {
                    expectedSha256 = InstallerWorkflow.NormalizeSha256Hex(fieldSha ?? string.Empty);
                }
                else
                {
                    expectedSha256 = validatedQuerySha;
                }
                noLaunch = string.Equals(GetParam("noLaunch"), "true", StringComparison.OrdinalIgnoreCase);
                reinstallOnMismatch = string.Equals(GetParam("reinstallOnAuthorMismatch"), "true", StringComparison.OrdinalIgnoreCase);
                enableBootstrap = string.Equals(GetParam("bootstrap"), "true", StringComparison.OrdinalIgnoreCase);
                bootstrapClient = GetParam("bootstrapClient");
                string? GetRawPortParam(string key)
                {
                    List<string> queryVals = GetAllRawQueryParams(request.Url?.Query, key);
                    if (queryVals.Count > 1)
                    {
                        throw new ArgumentException($"Duplicate '{key}' query parameters are not permitted.");
                    }
                    bool hasField = fields.TryGetValue(key, out string? fieldVal);
                    if (hasField && queryVals.Count == 1)
                    {
                        throw new ArgumentException($"Ambiguous '{key}': specified in both form field and query string.");
                    }
                    return hasField ? fieldVal : (queryVals.Count == 1 ? queryVals[0] : null);
                }

                sdbPort = ParseOptionalPort(GetRawPortParam("sdbPort"), "sdbPort", sdbPort);
                restPort = ParseOptionalPort(GetRawPortParam("restPort"), "restPort", restPort);
                heraldPort = ParseOptionalPort(GetRawPortParam("heraldPort"), "heraldPort", heraldPort);

                uploadedTempDir = InstallerWorkflow.CreatePrivateTempDirectory();
                uploadedTpkPath = Path.Combine(uploadedTempDir, "uploaded.tpk");
                await File.WriteAllBytesAsync(uploadedTpkPath, packageBytes, ct).ConfigureAwait(false);
            }

            if (string.IsNullOrWhiteSpace(tvIp))
            {
                throw new ArgumentException("Missing required 'tvIp' parameter.");
            }

            ValidatePort(sdbPort, "sdbPort");
            ValidatePort(restPort, "restPort");
            ValidatePort(heraldPort, "heraldPort");

            string normalizedTvIp = tvIp.Trim();
            string tvLockKey = CanonicalizeTvLockKey(normalizedTvIp, sdbPort);
            string safeProfile = CertificateProfileStore.ValidateProfileName(profileName);
            string jobId = Guid.NewGuid().ToString("N");

            // Prevent overlapping installs against the same TV using canonicalized host:port
            // (so equivalent representations such as 127.0.0.1, ::ffff:127.0.0.1, localhost, and 127.1 serialize).
            if (!_activeTvJobs.TryAdd(tvLockKey, jobId))
            {
                string existingId = _activeTvJobs.TryGetValue(tvLockKey, out string? active) ? active : "active";
                throw new ConflictException($"An installation job ('{existingId}') is already running for TV '{normalizedTvIp}'.");
            }

            PruneRetainedJobs();
            var jobState = new InstallJobState(jobId, normalizedTvIp, safeProfile);
            _jobs[jobId] = jobState;

            var installOptions = new InstallOptions
            {
                TvIp = normalizedTvIp,
                ProfileName = safeProfile,
                LocalTpkPath = uploadedTpkPath,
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
                HeraldProbeTimeout = _options.HeraldProbeTimeout
            };

            string? dirToCleanup = uploadedTempDir;
            uploadedTempDir = null; // Ownership transferred to background job.

            TrackBackgroundTask(async () =>
            {
                try
                {
                    InstallResult result = await _workflow.RunInstallAsync(
                        installOptions,
                        onProgress: evt => jobState.AddEvent(evt.Stage, evt.Percent, evt.Message),
                        ct: _cts?.Token ?? CancellationToken.None).ConfigureAwait(false);
                    if (result.Success || result.PackageInstalled)
                    {
                        string status;
                        try { status = Updates.AfterInstall(installOptions, result, autoUpdates); }
                        catch (Exception) { status = "attention"; }
                        result = result with { UpdateStatus = status };
                    }
                    jobState.MarkCompleted(result);
                }
                catch (Exception ex)
                {
                    jobState.MarkCompleted(new InstallResult
                    {
                        Success = false,
                        Blocker = InstallerWorkflow.BlockerInstallFailed,
                        Error = ex.Message,
                        TvIp = installOptions.TvIp
                    });
                }
                finally
                {
                    _activeTvJobs.TryRemove(new KeyValuePair<string, string>(tvLockKey, jobId));
                    if (dirToCleanup is not null)
                    {
                        InstallerWorkflow.TryDeleteDirectory(dirToCleanup);
                    }
                    PruneRetainedJobs();
                }
            });

            await WriteJsonAsync(response, 202, new
            {
                jobId,
                status = jobState.Status,
                stage = jobState.Stage
            }, ct).ConfigureAwait(false);
        }
        catch
        {
            if (uploadedTempDir is not null)
            {
                InstallerWorkflow.TryDeleteDirectory(uploadedTempDir);
            }
            throw;
        }
    }

    private Task HandleGetJobAsync(string jobId, HttpListenerResponse response, CancellationToken ct)
    {
        if (string.IsNullOrWhiteSpace(jobId) || !_jobs.TryGetValue(jobId, out InstallJobState? job))
        {
            return WriteJsonAsync(response, 404, new { error = $"Unknown job id '{jobId}'." }, ct);
        }

        return WriteJsonAsync(response, 200, job.CreateSnapshot(consumeBootstrapSecret: true), ct);
    }

    private async Task HandleLaunchAsync(HttpListenerRequest request, HttpListenerResponse response, CancellationToken ct)
    {
        using JsonDocument doc = await ReadRequiredJsonAsync(request, ct).ConfigureAwait(false);
        JsonElement root = doc.RootElement;
        string tvIp = TryGetString(root, "tvIp") ?? TryGetString(root, "ip")
            ?? throw new ArgumentException("Missing required 'tvIp' field.");
        string appId = TryGetString(root, "appId") ?? CliCommandRouter.DefaultAppId;
        int sdbPort = ReadOptionalPort(root, "sdbPort", _options.DefaultSdbPort, request);

        await using var sdb = new SdbClient(tvIp.Trim(), sdbPort, authKeyProvider: _sdbAuthKeyProvider);
        await sdb.ConnectAsync(ct).ConfigureAwait(false);
        int? pid = await sdb.LaunchAppAsync(appId, ct).ConfigureAwait(false);

        await WriteJsonAsync(response, 200, new { success = true, tvIp = tvIp.Trim(), appId, pid }, ct)
            .ConfigureAwait(false);
    }

    private async Task HandleUninstallAsync(HttpListenerRequest request, HttpListenerResponse response, CancellationToken ct)
    {
        using JsonDocument doc = await ReadRequiredJsonAsync(request, ct).ConfigureAwait(false);
        JsonElement root = doc.RootElement;
        string tvIp = TryGetString(root, "tvIp") ?? TryGetString(root, "ip")
            ?? throw new ArgumentException("Missing required 'tvIp' field.");
        string packageId = TryGetString(root, "packageId") ?? TryGetString(root, "pkgId") ?? CliCommandRouter.DefaultPackageId;
        int sdbPort = ReadOptionalPort(root, "sdbPort", _options.DefaultSdbPort, request);

        string key = CanonicalizeTvLockKey(tvIp, sdbPort);
        if (!_activeTvJobs.TryAdd(key, "uninstall")) throw new ConflictException("TV is busy.");
        SdbInstallResult result;
        try
        {
            await using var sdb = new SdbClient(tvIp.Trim(), sdbPort, authKeyProvider: _sdbAuthKeyProvider);
            await sdb.ConnectAsync(ct).ConfigureAwait(false);
            result = await sdb.UninstallPackageAsync(packageId, cancellationToken: ct).ConfigureAwait(false);
            if (result.Success && packageId == CliCommandRouter.DefaultPackageId)
                Updates.Remove(key[..key.LastIndexOf(':')]);
        }
        finally { _activeTvJobs.TryRemove(key, out _); }

        await WriteJsonAsync(response, result.Success ? 200 : 400, new
        {
            tvIp = tvIp.Trim(),
            packageId,
            result
        }, ct).ConfigureAwait(false);
    }

    internal void TrackBackgroundTask(Func<Task> work)
    {
        long id = Interlocked.Increment(ref _nextBgTaskId);
        var registered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        Task task = Task.Run(async () =>
        {
            try
            {
                await work().ConfigureAwait(false);
            }
            finally
            {
                await registered.Task.ConfigureAwait(false);
                _backgroundTasks.TryRemove(id, out _);
            }
        });
        _backgroundTasks[id] = task;
        registered.TrySetResult();
    }

    private void PruneRetainedJobs()
    {
        DateTimeOffset cutoff = DateTimeOffset.UtcNow - TerminalJobTtl;
        foreach (KeyValuePair<string, InstallJobState> kv in _jobs)
        {
            InstallJobSnapshot snap = kv.Value.CreateSnapshot();
            if (snap.Status is "done" or "failed" && snap.UpdatedUtc < cutoff)
            {
                _jobs.TryRemove(kv.Key, out _);
            }
        }

        if (_jobs.Count <= MaxRetainedJobs)
        {
            return;
        }

        var terminalOldest = _jobs
            .Select(kv => (kv.Key, Snap: kv.Value.CreateSnapshot()))
            .Where(x => x.Snap.Status is "done" or "failed")
            .OrderBy(x => x.Snap.UpdatedUtc)
            .ToList();

        int excess = _jobs.Count - MaxRetainedJobs;
        for (int i = 0; i < excess && i < terminalOldest.Count; i++)
        {
            _jobs.TryRemove(terminalOldest[i].Key, out _);
        }
    }

    private static DateTimeOffset ComputeCapturedTokenExpiryUtc(SamsungOAuthResult result)
    {
        DateTimeOffset now = DateTimeOffset.UtcNow;
        if (result.ExpiresInSeconds is int secs)
        {
            TimeSpan clamped = TimeSpan.FromSeconds(Math.Clamp(secs, 0, (int)MaxCapturedTokenTtl.TotalSeconds));
            return now + clamped;
        }

        return now + DefaultCapturedTokenTtl;
    }

    private void ExpireCapturedOAuthLocked()
    {
        if (_capturedOAuth is not null &&
            _capturedOAuthExpiresUtc.HasValue &&
            DateTimeOffset.UtcNow >= _capturedOAuthExpiresUtc.Value)
        {
            _capturedOAuth = null;
            _capturedOAuthExpiresUtc = null;
            if (_oauthState == "captured")
            {
                _oauthState = "expired";
            }
        }
    }

    private SamsungOAuthResult? ConsumeCapturedOAuth(string? requestedFlowId)
    {
        lock (_oauthLock)
        {
            ExpireCapturedOAuthLocked();
            if (_capturedOAuth is null)
            {
                return null;
            }

            if (string.IsNullOrWhiteSpace(requestedFlowId) ||
                !string.Equals(requestedFlowId.Trim(), _oauthFlowId, StringComparison.Ordinal))
            {
                throw new ArgumentException("A matching OAuth flowId is required to consume the active sign-in session.");
            }

            SamsungOAuthResult consumed = _capturedOAuth;
            _capturedOAuth = null;
            _capturedOAuthExpiresUtc = null;
            return consumed;
        }
    }

    private (string? FlowId, string State, bool HasToken, string? UserId, string? Email, string? Error) GetOAuthStateSnapshot(
        string? requestedFlowId)
    {
        lock (_oauthLock)
        {
            ExpireCapturedOAuthLocked();
            if (_oauthFlowId is not null &&
                (string.IsNullOrWhiteSpace(requestedFlowId) ||
                 !string.Equals(requestedFlowId.Trim(), _oauthFlowId, StringComparison.Ordinal)))
            {
                return (requestedFlowId?.Trim(), "stale", false, null, null, null);
            }

            return (
                _oauthFlowId,
                _oauthState,
                _capturedOAuth is not null,
                _capturedOAuth?.UserId,
                _capturedOAuth?.Email,
                _oauthError);
        }
    }

    private void CancelExistingOAuthLoopback()
    {
        CancellationTokenSource? toCancel;
        lock (_oauthLock)
        {
            toCancel = _oauthLoopbackCts;
            _oauthLoopbackCts = null;
        }

        if (toCancel is not null)
        {
            try { toCancel.Cancel(); } catch { }
            toCancel.Dispose();
        }
    }

    private static bool IsLoopbackBindAddress(string bind)
    {
        if (string.Equals(bind, "localhost", StringComparison.OrdinalIgnoreCase) ||
            string.Equals(bind, "127.0.0.1", StringComparison.Ordinal))
        {
            return true;
        }

        // .NET 8 managed HttpListener on Linux rejects bracketed IPv6 prefixes (e.g. http://[::1]:port/).
        return IPAddress.TryParse(bind, out IPAddress? ip) &&
               ip.AddressFamily == System.Net.Sockets.AddressFamily.InterNetwork &&
               IPAddress.IsLoopback(ip);
    }

    internal static string CanonicalizeTvLockKey(string tvIp, int sdbPort)
    {
        string raw = tvIp.Trim();
        if (raw.StartsWith('[') && raw.EndsWith(']') && raw.Length > 2)
        {
            raw = raw[1..^1].Trim();
        }

        string trimmedDot = raw.TrimEnd('.');
        if (string.Equals(trimmedDot, "localhost", StringComparison.OrdinalIgnoreCase))
        {
            return $"127.0.0.1:{sdbPort}";
        }

        if (IPAddress.TryParse(trimmedDot, out IPAddress? parsed))
        {
            IPAddress normalized = NormalizeIp(parsed);
            return $"{normalized.ToString().ToLowerInvariant()}:{sdbPort}";
        }

        return $"{trimmedDot.ToLowerInvariant()}:{sdbPort}";
    }

    private static string[] IngressPeer(string text) =>
        IPAddress.TryParse(text.Trim(), out IPAddress? ip) && !ip.Equals(IPAddress.Any) && !ip.Equals(IPAddress.IPv6Any)
            ? [ip.ToString(), "127.0.0.1", "::1"]
            : throw new ArgumentException("HERALD_TIZEN_INGRESS_IP must be one IP address.");

    private bool IsAllowedIngressClient(IPAddress? remoteAddress)
    {
        if (remoteAddress is null)
        {
            return false;
        }

        IPAddress normalized = NormalizeIp(remoteAddress);
        return _allowedIngressIps.Contains(normalized);
    }

    private static IPAddress NormalizeIp(IPAddress address) =>
        address.IsIPv4MappedToIPv6 ? address.MapToIPv4() : address;

    private static string NormalizePath(string rawPath)
    {
        if (string.IsNullOrWhiteSpace(rawPath) || rawPath == "/")
        {
            return "/";
        }

        string trimmed = rawPath.Length > 1 ? rawPath.TrimEnd('/') : rawPath;
        return trimmed.Length == 0 ? "/" : trimmed;
    }

    private static async Task WriteEmbeddedAssetAsync(
        HttpListenerResponse response,
        string resourceName,
        string contentType,
        bool isHtml,
        CancellationToken ct)
    {
        Assembly asm = typeof(WebWizardServer).Assembly;
        await using Stream? stream = asm.GetManifestResourceStream(resourceName);
        if (stream is null)
        {
            await WriteJsonAsync(response, 404, new { error = $"Embedded asset '{resourceName}' missing." }, ct)
                .ConfigureAwait(false);
            return;
        }

        using var ms = new MemoryStream();
        await stream.CopyToAsync(ms, ct).ConfigureAwait(false);
        byte[] bytes = ms.ToArray();

        response.StatusCode = 200;
        response.ContentType = contentType;
        response.Headers["Cache-Control"] = "no-store";
        response.Headers["X-Content-Type-Options"] = "nosniff";
        response.Headers["Referrer-Policy"] = "no-referrer";
        if (isHtml)
        {
            response.Headers["Content-Security-Policy"] =
                "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; form-action 'self'; object-src 'none'";
        }

        response.ContentLength64 = bytes.Length;
        await response.OutputStream.WriteAsync(bytes, ct).ConfigureAwait(false);
        response.OutputStream.Close();
        response.Close();
    }

    private static async Task WriteJsonAsync(
        HttpListenerResponse response,
        int statusCode,
        object payload,
        CancellationToken ct)
    {
        byte[] bytes = JsonSerializer.SerializeToUtf8Bytes(payload, JsonOptions);
        response.StatusCode = statusCode;
        response.ContentType = "application/json; charset=utf-8";
        response.Headers["Cache-Control"] = "no-store";
        response.Headers["X-Content-Type-Options"] = "nosniff";
        response.Headers["Referrer-Policy"] = "no-referrer";
        response.ContentLength64 = bytes.Length;
        await response.OutputStream.WriteAsync(bytes, ct).ConfigureAwait(false);
        response.OutputStream.Close();
        response.Close();
    }

    private static async Task TryWriteErrorAsync(
        HttpListenerResponse response,
        int statusCode,
        string message,
        CancellationToken ct)
    {
        try
        {
            await WriteJsonAsync(response, statusCode, new { error = message }, ct).ConfigureAwait(false);
        }
        catch
        {
            try { response.Abort(); } catch { }
        }
    }

    private static async Task<JsonDocument> ReadRequiredJsonAsync(HttpListenerRequest request, CancellationToken ct)
    {
        byte[] bytes = await ReadBoundedBytesAsync(request.InputStream, MaxJsonBodyBytes, "JSON request body", ct)
            .ConfigureAwait(false);
        if (bytes.Length == 0)
        {
            throw new ArgumentException("Request JSON body is empty.");
        }

        return JsonDocument.Parse(bytes);
    }

    private static async Task<JsonDocument?> ReadOptionalJsonAsync(HttpListenerRequest request, CancellationToken ct)
    {
        byte[] bytes = await ReadBoundedBytesAsync(request.InputStream, MaxJsonBodyBytes, "JSON request body", ct)
            .ConfigureAwait(false);
        return bytes.Length == 0 ? null : JsonDocument.Parse(bytes);
    }

    private static async Task<byte[]> ReadBoundedBytesAsync(
        Stream stream,
        long maxBytes,
        string label,
        CancellationToken ct)
    {
        using var ms = new MemoryStream();
        byte[] buffer = new byte[32 * 1024];
        long total = 0;
        while (true)
        {
            int read = await stream.ReadAsync(buffer, ct).ConfigureAwait(false);
            if (read == 0)
            {
                break;
            }

            total += read;
            if (total > maxBytes)
            {
                throw new PayloadTooLargeException($"{label} exceeds maximum allowed size of {maxBytes} bytes.");
            }

            ms.Write(buffer, 0, read);
        }

        return ms.ToArray();
    }

    /// <summary>
    /// Extracts uploaded file bytes from either raw binary body or RFC 7578 multipart/form-data,
    /// matching ONLY complete MIME boundary delimiter lines (never splitting on "--boundary" inside binary data).
    /// </summary>
    internal static byte[] ExtractUploadedPayload(
        string? contentType,
        byte[] rawBody,
        out Dictionary<string, string> formFields)
    {
        formFields = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        if (string.IsNullOrWhiteSpace(contentType) ||
            !contentType.StartsWith("multipart/form-data", StringComparison.OrdinalIgnoreCase))
        {
            return rawBody;
        }

        string? boundary = ExtractBoundary(contentType);
        if (string.IsNullOrEmpty(boundary))
        {
            throw new ArgumentException("multipart/form-data request is missing boundary parameter.");
        }

        byte[] dashBoundary = Encoding.ASCII.GetBytes("--" + boundary);
        byte[] headerEndMarker = "\r\n\r\n"u8.ToArray();
        byte[]? filePayload = null;

        int pos = FindMimeBoundaryLine(rawBody, dashBoundary, 0, requireLeadingCrlf: false, out bool isClosing, out int afterBoundaryLine);
        if (pos < 0)
        {
            throw new ArgumentException("multipart/form-data request does not contain a valid starting boundary.");
        }

        while (!isClosing)
        {
            int partStart = afterBoundaryLine;
            int nextPos = FindMimeBoundaryLine(rawBody, dashBoundary, partStart, requireLeadingCrlf: true, out bool nextIsClosing, out int nextAfterLine);
            if (nextPos < 0)
            {
                throw new ArgumentException("multipart/form-data request is missing a terminating boundary.");
            }

            // nextPos points to the leading "\r\n" immediately before "--boundary".
            int partEnd = nextPos;
            int headerEnd = IndexOfSequence(rawBody, headerEndMarker, partStart);
            if (headerEnd >= 0 && headerEnd < partEnd)
            {
                string headersText = Encoding.UTF8.GetString(rawBody, partStart, headerEnd - partStart);
                int bodyStart = headerEnd + headerEndMarker.Length;
                int bodyLen = Math.Max(0, partEnd - bodyStart);
                ParseContentDisposition(headersText, out string? name, out bool hasFileName);

                if (hasFileName)
                {
                    filePayload = new byte[bodyLen];
                    Buffer.BlockCopy(rawBody, bodyStart, filePayload, 0, bodyLen);
                }
                else if (!string.IsNullOrWhiteSpace(name))
                {
                    if ((string.Equals(name, "sha256", StringComparison.OrdinalIgnoreCase) ||
                         string.Equals(name, "sdbPort", StringComparison.OrdinalIgnoreCase) ||
                         string.Equals(name, "restPort", StringComparison.OrdinalIgnoreCase) ||
                         string.Equals(name, "heraldPort", StringComparison.OrdinalIgnoreCase)) &&
                        formFields.ContainsKey(name))
                    {
                        throw new ArgumentException($"Duplicate '{name}' multipart form fields are not permitted.");
                    }
                    formFields[name] = Encoding.UTF8.GetString(rawBody, bodyStart, bodyLen).Trim();
                }
            }

            isClosing = nextIsClosing;
            afterBoundaryLine = nextAfterLine;
        }

        if (filePayload is null)
        {
            throw new ArgumentException("multipart/form-data upload did not contain a file part.");
        }

        return filePayload;
    }

    private static int FindMimeBoundaryLine(
        byte[] buf,
        byte[] dashBoundary,
        int searchFrom,
        bool requireLeadingCrlf,
        out bool isClosing,
        out int afterBoundaryLine)
    {
        isClosing = false;
        afterBoundaryLine = -1;

        int cursor = searchFrom;
        while (cursor <= buf.Length - dashBoundary.Length)
        {
            int idx = IndexOfSequence(buf, dashBoundary, cursor);
            if (idx < 0)
            {
                return -1;
            }

            bool validPrefix;
            int lineStart;
            if (requireLeadingCrlf)
            {
                validPrefix = idx >= searchFrom + 2 && buf[idx - 2] == '\r' && buf[idx - 1] == '\n';
                lineStart = idx - 2;
            }
            else
            {
                validPrefix = idx == 0 || (idx >= 2 && buf[idx - 2] == '\r' && buf[idx - 1] == '\n');
                lineStart = idx >= 2 && buf[idx - 2] == '\r' && buf[idx - 1] == '\n' ? idx - 2 : idx;
            }

            if (validPrefix)
            {
                int afterToken = idx + dashBoundary.Length;
                // Closing boundary: "--boundary--" followed by optional linear whitespace + CRLF or EOF.
                if (afterToken + 2 <= buf.Length && buf[afterToken] == '-' && buf[afterToken + 1] == '-')
                {
                    int tail = SkipLinearWhitespace(buf, afterToken + 2);
                    if (tail == buf.Length)
                    {
                        isClosing = true;
                        afterBoundaryLine = tail;
                        return lineStart;
                    }
                    if (tail + 2 <= buf.Length && buf[tail] == '\r' && buf[tail + 1] == '\n')
                    {
                        isClosing = true;
                        afterBoundaryLine = tail + 2;
                        return lineStart;
                    }
                }
                else
                {
                    int tail = SkipLinearWhitespace(buf, afterToken);
                    if (tail + 2 <= buf.Length && buf[tail] == '\r' && buf[tail + 1] == '\n')
                    {
                        isClosing = false;
                        afterBoundaryLine = tail + 2;
                        return lineStart;
                    }
                }
            }

            cursor = idx + 1;
        }

        return -1;
    }

    private static int SkipLinearWhitespace(byte[] buf, int offset)
    {
        int i = offset;
        while (i < buf.Length && (buf[i] == ' ' || buf[i] == '\t'))
        {
            i++;
        }
        return i;
    }

    private static string? ExtractBoundary(string contentType)
    {
        foreach (string part in contentType.Split(';', StringSplitOptions.RemoveEmptyEntries))
        {
            string trimmed = part.Trim();
            if (trimmed.StartsWith("boundary=", StringComparison.OrdinalIgnoreCase))
            {
                return trimmed["boundary=".Length..].Trim().Trim('"');
            }
        }

        return null;
    }

    private static void ParseContentDisposition(string headersText, out string? name, out bool hasFileName)
    {
        name = null;
        hasFileName = false;
        foreach (string line in headersText.Split("\r\n", StringSplitOptions.RemoveEmptyEntries))
        {
            if (!line.StartsWith("Content-Disposition:", StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }

            foreach (string segment in line.Split(';', StringSplitOptions.RemoveEmptyEntries))
            {
                string s = segment.Trim();
                if (s.StartsWith("name=", StringComparison.OrdinalIgnoreCase))
                {
                    name = s["name=".Length..].Trim().Trim('"');
                }
                else if (s.StartsWith("filename=", StringComparison.OrdinalIgnoreCase))
                {
                    hasFileName = true;
                }
            }
        }
    }

    private static int IndexOfSequence(byte[] haystack, byte[] needle, int startIndex)
    {
        if (needle.Length == 0 || startIndex > haystack.Length - needle.Length)
        {
            return -1;
        }

        ReadOnlySpan<byte> h = haystack.AsSpan(startIndex);
        int rel = h.IndexOf(needle);
        return rel < 0 ? -1 : startIndex + rel;
    }

    private static string? GetQueryParam(HttpListenerRequest request, string key)
    {
        string? raw = request.QueryString[key];
        return string.IsNullOrWhiteSpace(raw) ? null : raw.Trim();
    }

    private static List<string> GetAllRawQueryParams(string? rawQuery, string key)
    {
        var values = new List<string>();
        if (string.IsNullOrEmpty(rawQuery))
        {
            return values;
        }

        string trimmed = rawQuery.StartsWith('?') ? rawQuery[1..] : rawQuery;
        foreach (string part in trimmed.Split('&', StringSplitOptions.RemoveEmptyEntries))
        {
            int eq = part.IndexOf('=');
            string rawKey = eq >= 0 ? part[..eq] : part;
            string decodedKey = Uri.UnescapeDataString(rawKey.Replace('+', ' '));
            if (string.Equals(decodedKey, key, StringComparison.OrdinalIgnoreCase))
            {
                values.Add(eq >= 0 ? Uri.UnescapeDataString(part[(eq + 1)..].Replace('+', ' ')) : string.Empty);
            }
        }

        return values;
    }

    private static string? TryGetString(JsonElement obj, string name) =>
        obj.ValueKind == JsonValueKind.Object &&
        obj.TryGetProperty(name, out JsonElement el) &&
        el.ValueKind == JsonValueKind.String
            ? el.GetString()
            : null;

    private static bool? TryGetBool(JsonElement obj, string name) =>
        obj.ValueKind == JsonValueKind.Object &&
        obj.TryGetProperty(name, out JsonElement el) &&
        el.ValueKind is JsonValueKind.True or JsonValueKind.False
            ? el.GetBoolean()
            : null;

    private static string? GetSingleRawQueryParam(string? rawQuery, string key)
    {
        List<string> vals = GetAllRawQueryParams(rawQuery, key);
        if (vals.Count > 1)
        {
            throw new ArgumentException($"Duplicate '{key}' query parameters are not permitted.");
        }
        return vals.Count == 1 ? vals[0] : null;
    }

    private static int ReadOptionalPort(JsonElement obj, string name, int fallback, HttpListenerRequest? request = null)
    {
        string? queryVal = request is not null ? GetSingleRawQueryParam(request.Url?.Query, name) : null;
        int jsonPropCount = 0;
        JsonElement el = default;
        if (obj.ValueKind == JsonValueKind.Object)
        {
            foreach (JsonProperty prop in obj.EnumerateObject())
            {
                if (string.Equals(prop.Name, name, StringComparison.OrdinalIgnoreCase))
                {
                    jsonPropCount++;
                    el = prop.Value;
                }
            }
        }

        if (jsonPropCount > 1)
        {
            throw new ArgumentException($"Duplicate '{name}' properties in JSON body are not permitted.");
        }

        if (jsonPropCount == 1)
        {
            if (queryVal is not null)
            {
                throw new ArgumentException($"Ambiguous '{name}': specified in both JSON body and query string.");
            }

            if (el.ValueKind != JsonValueKind.Number || !el.TryGetInt32(out int v))
            {
                throw new ArgumentException($"Invalid '{name}' value: port must be an integer between 1 and 65535.");
            }

            ValidatePort(v, name);
            return v;
        }

        if (queryVal is not null)
        {
            return ParseOptionalPort(queryVal, name, fallback);
        }

        return fallback;
    }

    private static int ParseOptionalPort(string? raw, string name, int fallback)
    {
        if (raw is null)
        {
            return fallback;
        }

        string trimmed = raw.Trim();
        if (trimmed.Length == 0 ||
            !int.TryParse(trimmed, NumberStyles.None, CultureInfo.InvariantCulture, out int v))
        {
            throw new ArgumentException($"Invalid '{name}' value: port must be an integer between 1 and 65535.");
        }

        ValidatePort(v, name);
        return v;
    }

    private static void ValidatePort(int port, string name)
    {
        if (port is < 1 or > 65535)
        {
            throw new ArgumentException($"Invalid '{name}' value {port}: port must be between 1 and 65535.");
        }
    }

    private static int AllocateFreeLoopbackPort()
    {
        using var tcp = new TcpListener(IPAddress.Loopback, 0);
        tcp.Start();
        return ((IPEndPoint)tcp.LocalEndpoint).Port;
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        CancelExistingOAuthLoopback();
        try { _cts?.Cancel(); } catch { }
        try { _listener?.Stop(); } catch { }
        try { _listener?.Close(); } catch { }
        try { _updateLoop?.Wait(TimeSpan.FromSeconds(2)); } catch { }
        try { _acceptLoop?.Wait(TimeSpan.FromSeconds(2)); } catch { }
        _cts?.Dispose();
    }

    public async ValueTask DisposeAsync()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        CancelExistingOAuthLoopback();
        try { _cts?.Cancel(); } catch { }
        try { _listener?.Stop(); } catch { }
        try { _listener?.Close(); } catch { }
        if (_updateLoop is not null)
        {
            try { await _updateLoop.WaitAsync(TimeSpan.FromSeconds(2)).ConfigureAwait(false); } catch { }
        }
        if (_acceptLoop is not null)
        {
            try { await _acceptLoop.WaitAsync(TimeSpan.FromSeconds(2)).ConfigureAwait(false); } catch { }
        }

        Task[] tasks = _backgroundTasks.Values.ToArray();
        if (tasks.Length > 0)
        {
            try { await Task.WhenAll(tasks).WaitAsync(TimeSpan.FromSeconds(2)).ConfigureAwait(false); } catch { }
        }

        _cts?.Dispose();
    }

    private sealed class PayloadTooLargeException(string message) : Exception(message);
    private sealed class ConflictException(string message) : Exception(message);
}
