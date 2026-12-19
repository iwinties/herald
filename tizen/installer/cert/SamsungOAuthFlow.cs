using System.Net;
using System.Text;
using System.Text.Json;
using System.Xml;
using System.Xml.Linq;

namespace Herald.TizenInstaller.Cert;

/// <summary>
/// Transient Samsung Account OAuth2 sign-in result. Never persisted to disk or logged.
/// </summary>
public sealed class SamsungOAuthResult
{
    public string AccessToken { get; }
    public string UserId { get; }
    public string Email { get; }
    public int? ExpiresInSeconds { get; }

    public SamsungOAuthResult(string accessToken, string userId, string email, int? expiresInSeconds = null)
    {
        if (string.IsNullOrWhiteSpace(accessToken))
        {
            throw new ArgumentException("Access token is required.", nameof(accessToken));
        }

        if (string.IsNullOrWhiteSpace(userId))
        {
            throw new ArgumentException("User ID is required.", nameof(userId));
        }

        AccessToken = accessToken.Trim();
        UserId = userId.Trim();
        Email = string.IsNullOrWhiteSpace(email) ? string.Empty : email.Trim();
        ExpiresInSeconds = expiresInSeconds;
    }

    public override string ToString()
    {
        return $"SamsungOAuthResult {{ UserId = {UserId}, Email = {Email}, AccessToken = [REDACTED], ExpiresInSeconds = {ExpiresInSeconds} }}";
    }
}

/// <summary>
/// Handles Samsung Account OAuth2 authorization URL construction, callback parsing
/// (full URL, raw query string, URL/form JSON code payload, or raw JSON), optional
/// loopback HTTP capture, and fallback profile email lookup.
/// </summary>
public sealed class SamsungOAuthFlow
{
    private const int MaxCallbackBodyBytes = 64 * 1024;
    private const int MaxProfileResponseBytes = 64 * 1024;

    private static readonly string[] TokenKeys = ["access_token", "accessToken", "auth_token"];
    private static readonly string[] UserIdKeys = ["userId", "user_id", "uid"];
    private static readonly string[] EmailKeys = ["inputEmailID", "email", "userEmail", "loginId", "login_id"];
    private static readonly string[] ExpiryKeys = ["access_token_expires_in", "expires_in", "expiresIn"];
    private static readonly string[] ErrorKeys = ["error", "errorCode", "error_description", "errorMessage"];

    private readonly SamsungCertEndpoints _endpoints;

    public SamsungOAuthFlow(SamsungCertEndpoints? endpoints = null)
    {
        _endpoints = endpoints ?? SamsungCertEndpoints.Default;
    }

    public string BuildAuthorizeUrl()
    {
        var baseUrl = _endpoints.OAuthAuthorizeBaseUrl;
        var sep = baseUrl.Contains('?', StringComparison.Ordinal) ? "&" : "?";
        var serviceId = Uri.EscapeDataString(_endpoints.OAuthServiceId);
        var redirectUri = NeedsRedirectEscaping(_endpoints.OAuthRedirectUri)
            ? Uri.EscapeDataString(_endpoints.OAuthRedirectUri)
            : _endpoints.OAuthRedirectUri;

        return $"{baseUrl}{sep}serviceID={serviceId}&actionID=StartOAuth2&accessToken=Y&redirect_uri={redirectUri}";
    }

    public static SamsungOAuthResult ParseCallbackInput(string rawInput, string? fallbackEmail = null)
    {
        if (string.IsNullOrWhiteSpace(rawInput))
        {
            throw new FormatException("Samsung OAuth callback input is empty.");
        }

        var trimmed = rawInput.Trim();
        var fields = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);

        if (trimmed.StartsWith('{'))
        {
            ExtractFromJson(trimmed, fields);
        }
        else if (TryExtractQueryOrFragmentFromUrl(trimmed, out var queryPart))
        {
            ExtractFromQueryOrForm(queryPart, fields);
        }
        else
        {
            var normalized = trimmed.StartsWith('?') || trimmed.StartsWith('#')
                ? trimmed[1..]
                : trimmed;
            ExtractFromQueryOrForm(normalized, fields);
        }

        if (fields.TryGetValue("code", out var rawCode) && !string.IsNullOrWhiteSpace(rawCode))
        {
            TryExtractJsonCode(rawCode, fields);
        }

        var accessToken = FirstNonEmpty(fields, TokenKeys);
        var userId = FirstNonEmpty(fields, UserIdKeys);

        if (string.IsNullOrWhiteSpace(accessToken))
        {
            var errorCode = FirstNonEmpty(fields, ["errorCode", "error"]);
            if (!string.IsNullOrWhiteSpace(errorCode) && IsSafeErrorCodeToken(errorCode))
            {
                throw new FormatException($"Samsung OAuth callback failed with error code '{errorCode}'.");
            }

            if (!string.IsNullOrWhiteSpace(FirstNonEmpty(fields, ErrorKeys)))
            {
                throw new FormatException("Samsung OAuth callback reported an authentication error.");
            }

            throw new FormatException("Samsung OAuth callback is missing required 'access_token'.");
        }

        if (string.IsNullOrWhiteSpace(userId))
        {
            throw new FormatException("Samsung OAuth callback is missing required 'userId'.");
        }

        var email = FirstNonEmpty(fields, EmailKeys);
        if (!string.IsNullOrWhiteSpace(email))
        {
            email = DecodePercentSequences(email).Trim();
        }
        else if (!string.IsNullOrWhiteSpace(fallbackEmail))
        {
            email = DecodePercentSequences(fallbackEmail).Trim();
        }
        else
        {
            email = string.Empty;
        }

        int? expiresIn = null;
        var expiryText = FirstNonEmpty(fields, ExpiryKeys);
        if (!string.IsNullOrWhiteSpace(expiryText) &&
            int.TryParse(expiryText.Trim(), out var parsedExpiry) &&
            parsedExpiry >= 0)
        {
            expiresIn = parsedExpiry;
        }

        return new SamsungOAuthResult(accessToken, userId, email, expiresIn);
    }

    public async Task<string?> TryFetchProfileEmailAsync(
        string accessToken,
        string userId,
        HttpClient http,
        CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(http);
        if (string.IsNullOrWhiteSpace(accessToken) || string.IsNullOrWhiteSpace(userId))
        {
            return null;
        }

        var profileUri = SamsungCertEndpoints.ValidateRemoteUri(
            _endpoints.ProfileInfoUrl,
            _endpoints.AllowInsecureLoopback,
            nameof(_endpoints.ProfileInfoUrl));

        using var request = new HttpRequestMessage(HttpMethod.Post, profileUri)
        {
            Content = new FormUrlEncodedContent(new Dictionary<string, string>
            {
                ["access_token"] = accessToken.Trim(),
                ["user_id"] = userId.Trim(),
                ["serviceID"] = _endpoints.OAuthServiceId
            })
        };

        try
        {
            using var response = await http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, ct)
                .ConfigureAwait(false);

            if (response.RequestMessage?.RequestUri is not null)
            {
                SamsungCertEndpoints.EnsureSafeRemoteUri(
                    response.RequestMessage.RequestUri,
                    _endpoints.AllowInsecureLoopback,
                    nameof(_endpoints.ProfileInfoUrl));
            }

            if (!response.IsSuccessStatusCode)
            {
                return null;
            }

            var body = await ReadBoundedStringAsync(response.Content, MaxProfileResponseBytes, ct)
                .ConfigureAwait(false);
            if (string.IsNullOrWhiteSpace(body))
            {
                return null;
            }

            var trimmed = body.Trim();
            if (trimmed.StartsWith('{'))
            {
                var fields = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
                ExtractFromJson(trimmed, fields);
                var email = FirstNonEmpty(fields, EmailKeys);
                return string.IsNullOrWhiteSpace(email) ? null : DecodePercentSequences(email).Trim();
            }

            if (trimmed.StartsWith('<'))
            {
                var xmlEmail = TryExtractEmailFromXml(trimmed);
                return string.IsNullOrWhiteSpace(xmlEmail) ? null : DecodePercentSequences(xmlEmail).Trim();
            }

            return null;
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch
        {
            return null;
        }
    }

    public Task<SamsungOAuthResult> WaitForLoopbackCallbackAsync(TimeSpan timeout, CancellationToken ct = default)
    {
        return WaitForLoopbackCallbackAsync(timeout, overridePort: null, fallbackEmail: null, onListening: null, ct);
    }

    public async Task<SamsungOAuthResult> WaitForLoopbackCallbackAsync(
        TimeSpan timeout,
        int? overridePort,
        string? fallbackEmail = null,
        Action<Uri>? onListening = null,
        CancellationToken ct = default)
    {
        if (timeout <= TimeSpan.Zero)
        {
            throw new ArgumentOutOfRangeException(nameof(timeout), "Timeout must be positive.");
        }

        var (port, pathWithTrailingSlash) = ResolveLoopbackBinding(overridePort);
        var loopbackPrefix = $"http://127.0.0.1:{port}{pathWithTrailingSlash}";
        var localhostPrefix = $"http://localhost:{port}{pathWithTrailingSlash}";

        using var listener = new HttpListener();
        listener.Prefixes.Add(loopbackPrefix);
        try
        {
            listener.Prefixes.Add(localhostPrefix);
        }
        catch (HttpListenerException)
        {
            // Keep 127.0.0.1 binding if localhost alias conflicts.
        }

        listener.Start();
        var boundUri = new Uri(loopbackPrefix);
        onListening?.Invoke(boundUri);

        using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeoutCts.CancelAfter(timeout);

        using var registration = timeoutCts.Token.Register(() =>
        {
            try
            {
                listener.Abort();
            }
            catch
            {
                // Listener may already be stopped or disposed.
            }
        });

        try
        {
            while (true)
            {
                HttpListenerContext context;
                try
                {
                    context = await listener.GetContextAsync().ConfigureAwait(false);
                }
                catch (Exception) when (timeoutCts.IsCancellationRequested)
                {
                    if (ct.IsCancellationRequested)
                    {
                        throw new OperationCanceledException("Samsung OAuth loopback wait was cancelled.", ct);
                    }

                    throw new TimeoutException(
                        $"Timed out after {timeout.TotalSeconds:F0}s waiting for Samsung Account OAuth callback on port {port}.");
                }

                var method = context.Request.HttpMethod.ToUpperInvariant();
                if (method == "OPTIONS")
                {
                    await WriteResponseAsync(context.Response, 204, string.Empty, "text/plain; charset=utf-8")
                        .ConfigureAwait(false);
                    continue;
                }

                if (method == "HEAD")
                {
                    await WriteResponseAsync(context.Response, 200, string.Empty, "text/html; charset=utf-8")
                        .ConfigureAwait(false);
                    continue;
                }

                if (method != "GET" && method != "POST")
                {
                    await WriteResponseAsync(context.Response, 405, "Method Not Allowed", "text/plain; charset=utf-8")
                        .ConfigureAwait(false);
                    continue;
                }

                string payload;
                if (method == "POST")
                {
                    var body = await ReadBoundedStreamStringAsync(
                        context.Request.InputStream,
                        context.Request.ContentEncoding ?? Encoding.UTF8,
                        MaxCallbackBodyBytes,
                        timeoutCts.Token).ConfigureAwait(false);
                    payload = !string.IsNullOrWhiteSpace(body)
                        ? body
                        : context.Request.Url?.AbsoluteUri ?? context.Request.RawUrl ?? string.Empty;
                }
                else
                {
                    payload = context.Request.Url?.AbsoluteUri ?? context.Request.RawUrl ?? string.Empty;
                }

                try
                {
                    var result = ParseCallbackInput(payload, fallbackEmail);
                    const string successHtml =
                        "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Herald Tizen Installer</title></head>" +
                        "<body style=\"font-family:system-ui,sans-serif;max-width:520px;margin:48px auto;padding:0 16px;\">" +
                        "<h1>Samsung Account sign-in received</h1>" +
                        "<p>You may close this browser tab and return to Herald Tizen Installer.</p>" +
                        "</body></html>";

                    await WriteResponseAsync(context.Response, 200, successHtml, "text/html; charset=utf-8")
                        .ConfigureAwait(false);
                    return result;
                }
                catch (FormatException)
                {
                    const string errorHtml =
                        "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Herald Tizen Installer</title></head>" +
                        "<body style=\"font-family:system-ui,sans-serif;max-width:520px;margin:48px auto;padding:0 16px;\">" +
                        "<h1>Incomplete Samsung Account callback</h1>" +
                        "<p>Required OAuth fields were not present in the callback. Please retry sign-in in Herald Tizen Installer.</p>" +
                        "</body></html>";

                    await WriteResponseAsync(context.Response, 400, errorHtml, "text/html; charset=utf-8")
                        .ConfigureAwait(false);
                    throw;
                }
            }
        }
        finally
        {
            try
            {
                if (listener.IsListening)
                {
                    listener.Stop();
                }

                listener.Close();
            }
            catch
            {
                // Ignore cleanup exceptions during shutdown.
            }
        }
    }

    private (int Port, string PathWithTrailingSlash) ResolveLoopbackBinding(int? overridePort)
    {
        var port = 4794;
        var path = "/signin/callback/";

        if (Uri.TryCreate(_endpoints.OAuthRedirectUri, UriKind.Absolute, out var redirectUri))
        {
            if (redirectUri.Port > 0)
            {
                port = redirectUri.Port;
            }

            if (!string.IsNullOrWhiteSpace(redirectUri.AbsolutePath))
            {
                path = redirectUri.AbsolutePath;
                if (!path.StartsWith('/'))
                {
                    path = "/" + path;
                }

                if (!path.EndsWith('/'))
                {
                    path += "/";
                }
            }
        }

        if (overridePort.HasValue)
        {
            if (overridePort.Value is <= 0 or > 65535)
            {
                throw new ArgumentOutOfRangeException(nameof(overridePort), "Port must be between 1 and 65535.");
            }

            port = overridePort.Value;
        }

        return (port, path);
    }

    private static bool NeedsRedirectEscaping(string redirectUri)
    {
        foreach (var ch in redirectUri)
        {
            if (ch is '&' or '#' or '?' or ' ' or '\r' or '\n' or '\t')
            {
                return true;
            }
        }

        return false;
    }

    private static bool TryExtractQueryOrFragmentFromUrl(string input, out string queryPart)
    {
        queryPart = string.Empty;

        if (!input.StartsWith("http://", StringComparison.OrdinalIgnoreCase) &&
            !input.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }

        var qIndex = input.IndexOf('?');
        var hashIndex = input.IndexOf('#');

        if (qIndex >= 0)
        {
            var afterQ = input[(qIndex + 1)..];
            var fragInAfter = afterQ.IndexOf('#');
            if (fragInAfter >= 0)
            {
                var beforeFrag = afterQ[..fragInAfter];
                var frag = afterQ[(fragInAfter + 1)..];
                queryPart = string.IsNullOrEmpty(beforeFrag) ? frag : $"{beforeFrag}&{frag}";
            }
            else
            {
                queryPart = afterQ;
            }

            return true;
        }

        if (hashIndex >= 0)
        {
            queryPart = input[(hashIndex + 1)..];
            return true;
        }

        return true;
    }

    private static void ExtractFromQueryOrForm(string input, Dictionary<string, string> fields)
    {
        if (string.IsNullOrWhiteSpace(input))
        {
            return;
        }

        var index = 0;
        while (index < input.Length)
        {
            var eqIndex = input.IndexOf('=', index);
            var ampIndex = input.IndexOf('&', index);

            if (eqIndex < 0 || (ampIndex >= 0 && ampIndex < eqIndex))
            {
                index = ampIndex < 0 ? input.Length : ampIndex + 1;
                continue;
            }

            var rawKey = input[index..eqIndex].Trim();
            var key = DecodePercentSequences(rawKey);
            var valueStart = eqIndex + 1;

            int valueEnd;
            if (string.Equals(key, "code", StringComparison.OrdinalIgnoreCase) &&
                valueStart < input.Length &&
                input[valueStart] == '{')
            {
                valueEnd = FindBalancedJsonObjectEnd(input, valueStart);
                if (valueEnd < 0)
                {
                    valueEnd = ampIndex < 0 ? input.Length : ampIndex;
                }
            }
            else
            {
                valueEnd = ampIndex < 0 ? input.Length : ampIndex;
            }

            var rawValue = input[valueStart..valueEnd];
            var decodedValue = DecodePercentSequences(rawValue);
            if (!string.IsNullOrWhiteSpace(key))
            {
                fields[key] = decodedValue;
            }

            index = valueEnd;
            if (index < input.Length && input[index] == '&')
            {
                index++;
            }
        }
    }

    private static int FindBalancedJsonObjectEnd(string input, int openBraceIndex)
    {
        var depth = 0;
        var inString = false;
        var escape = false;

        for (var i = openBraceIndex; i < input.Length; i++)
        {
            var ch = input[i];
            if (inString)
            {
                if (escape)
                {
                    escape = false;
                }
                else if (ch == '\\')
                {
                    escape = true;
                }
                else if (ch == '"')
                {
                    inString = false;
                }

                continue;
            }

            if (ch == '"')
            {
                inString = true;
            }
            else if (ch == '{')
            {
                depth++;
            }
            else if (ch == '}')
            {
                depth--;
                if (depth == 0)
                {
                    return i + 1;
                }
            }
        }

        return -1;
    }

    private static void TryExtractJsonCode(string rawCode, Dictionary<string, string> fields)
    {
        var candidate = rawCode.Trim();
        if (candidate.StartsWith('{') && TryExtractFromJson(candidate, fields))
        {
            return;
        }

        var percentDecoded = DecodePercentSequences(candidate).Trim();
        if (percentDecoded.StartsWith('{') && TryExtractFromJson(percentDecoded, fields))
        {
            return;
        }

        var formDecoded = WebUtility.UrlDecode(candidate).Trim();
        if (formDecoded.StartsWith('{'))
        {
            TryExtractFromJson(formDecoded, fields);
        }
    }

    private static void ExtractFromJson(string json, Dictionary<string, string> fields)
    {
        if (!TryExtractFromJson(json, fields))
        {
            throw new FormatException("Samsung OAuth callback JSON is malformed.");
        }
    }

    private static bool TryExtractFromJson(string json, Dictionary<string, string> fields)
    {
        try
        {
            using var doc = JsonDocument.Parse(json);
            if (doc.RootElement.ValueKind != JsonValueKind.Object)
            {
                return false;
            }

            ExtractJsonObject(doc.RootElement, fields);
            return true;
        }
        catch (JsonException)
        {
            return false;
        }
    }

    private static void ExtractJsonObject(JsonElement obj, Dictionary<string, string> fields)
    {
        foreach (var prop in obj.EnumerateObject())
        {
            switch (prop.Value.ValueKind)
            {
                case JsonValueKind.String:
                    var strVal = prop.Value.GetString();
                    if (strVal is not null)
                    {
                        fields[prop.Name] = strVal;
                    }

                    break;
                case JsonValueKind.Number:
                    fields[prop.Name] = prop.Value.GetRawText();
                    break;
                case JsonValueKind.Object when string.Equals(prop.Name, "code", StringComparison.OrdinalIgnoreCase):
                    ExtractJsonObject(prop.Value, fields);
                    break;
            }
        }
    }

    private static string? TryExtractEmailFromXml(string xml)
    {
        try
        {
            var settings = new XmlReaderSettings
            {
                DtdProcessing = DtdProcessing.Prohibit,
                XmlResolver = null
            };
            using var sr = new StringReader(xml);
            using var reader = XmlReader.Create(sr, settings);
            var doc = XDocument.Load(reader);
            foreach (var key in EmailKeys)
            {
                var el = doc.Descendants().FirstOrDefault(e =>
                    string.Equals(e.Name.LocalName, key, StringComparison.OrdinalIgnoreCase));
                if (el is not null && !string.IsNullOrWhiteSpace(el.Value))
                {
                    return el.Value.Trim();
                }
            }
        }
        catch
        {
            // Ignore malformed profile XML and fall back cleanly.
        }

        return null;
    }

    private static string? FirstNonEmpty(Dictionary<string, string> fields, string[] keys)
    {
        foreach (var key in keys)
        {
            if (fields.TryGetValue(key, out var val) && !string.IsNullOrWhiteSpace(val))
            {
                return val.Trim();
            }
        }

        return null;
    }

    private static string DecodePercentSequences(string input)
    {
        if (string.IsNullOrEmpty(input) || !input.Contains('%', StringComparison.Ordinal))
        {
            return input;
        }

        var bytes = new List<byte>(input.Length);
        var i = 0;
        while (i < input.Length)
        {
            if (input[i] == '%' &&
                i + 2 < input.Length &&
                TryParseHexByte(input[i + 1], input[i + 2], out var b))
            {
                bytes.Add(b);
                i += 3;
            }
            else
            {
                var encoded = Encoding.UTF8.GetBytes(input.AsSpan(i, 1).ToArray());
                bytes.AddRange(encoded);
                i++;
            }
        }

        return Encoding.UTF8.GetString(bytes.ToArray());
    }

    private static bool TryParseHexByte(char hi, char lo, out byte value)
    {
        value = 0;
        var h = HexValue(hi);
        var l = HexValue(lo);
        if (h < 0 || l < 0)
        {
            return false;
        }

        value = (byte)((h << 4) | l);
        return true;
    }

    private static int HexValue(char ch)
    {
        return ch switch
        {
            >= '0' and <= '9' => ch - '0',
            >= 'a' and <= 'f' => ch - 'a' + 10,
            >= 'A' and <= 'F' => ch - 'A' + 10,
            _ => -1
        };
    }

    private static bool IsSafeErrorCodeToken(string text)
    {
        if (string.IsNullOrWhiteSpace(text) || text.Length > 48)
        {
            return false;
        }

        foreach (char ch in text)
        {
            if (!(ch is (>= 'A' and <= 'Z') or (>= 'a' and <= 'z') or (>= '0' and <= '9') or '_' or '-' or '.'))
            {
                return false;
            }
        }

        return true;
    }

    private static async Task WriteResponseAsync(
        HttpListenerResponse response,
        int statusCode,
        string body,
        string contentType)
    {
        var bytes = Encoding.UTF8.GetBytes(body);
        response.StatusCode = statusCode;
        response.ContentType = contentType;
        response.Headers["Cache-Control"] = "no-store";
        response.ContentLength64 = bytes.Length;
        if (bytes.Length > 0)
        {
            await response.OutputStream.WriteAsync(bytes).ConfigureAwait(false);
        }

        response.OutputStream.Close();
        response.Close();
    }

    private static async Task<string> ReadBoundedStringAsync(HttpContent content, int maxBytes, CancellationToken ct)
    {
        await using var stream = await content.ReadAsStreamAsync(ct).ConfigureAwait(false);
        return await ReadBoundedStreamStringAsync(stream, Encoding.UTF8, maxBytes, ct).ConfigureAwait(false);
    }

    private static async Task<string> ReadBoundedStreamStringAsync(
        Stream stream,
        Encoding encoding,
        int maxBytes,
        CancellationToken ct)
    {
        using var ms = new MemoryStream();
        var buffer = new byte[4096];
        var total = 0;
        while (true)
        {
            var read = await stream.ReadAsync(buffer, ct).ConfigureAwait(false);
            if (read == 0)
            {
                break;
            }

            total += read;
            if (total > maxBytes)
            {
                throw new InvalidDataException($"HTTP payload exceeds maximum allowed size of {maxBytes} bytes.");
            }

            ms.Write(buffer, 0, read);
        }

        return encoding.GetString(ms.ToArray());
    }
}
