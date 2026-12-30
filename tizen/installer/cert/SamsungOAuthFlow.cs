using System.Net;
using System.Text;
using System.Text.Json;
using System.Xml;
using System.Xml.Linq;

namespace Herald.TizenInstaller.Cert;

/// <summary>
/// Thrown when only the bare Samsung OAuth return URL (<c>http://localhost:4794/signin/callback</c>)
/// is supplied without any query string or POST sign-in payload.
/// </summary>
public sealed class BareCallbackUrlException : FormatException
{
    public BareCallbackUrlException()
        : base("Samsung OAuth callback URL has no sign-in data (only the bare return address was pasted). Samsung sends the sign-in response in the POST body, not in the browser address bar.")
    {
    }
}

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

        if (Encoding.UTF8.GetByteCount(rawInput) > MaxCallbackBodyBytes)
        {
            throw new FormatException("Samsung OAuth callback input exceeds maximum allowed size.");
        }

        var trimmed = NormalizePastedCallbackInput(rawInput.Trim());
        if (string.IsNullOrWhiteSpace(trimmed))
        {
            throw new FormatException("Samsung OAuth callback input is empty.");
        }

        if (IsBareCallbackUrl(trimmed))
        {
            throw new BareCallbackUrlException();
        }

        var fields = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);

        if (trimmed.StartsWith('{'))
        {
            ExtractFromJson(trimmed, fields);
        }
        else if (TryExtractQueryOrFragmentFromUrl(trimmed, out var queryPart))
        {
            ExtractFromQueryOrForm(queryPart, fields);
        }
        else if (!TryExtractFromColonLines(trimmed, fields))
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

        // Fall back to an embedded JSON token object when no structured token or error was found above.
        if (string.IsNullOrWhiteSpace(FirstNonEmpty(fields, TokenKeys)) &&
            string.IsNullOrWhiteSpace(FirstNonEmpty(fields, ErrorKeys)))
        {
            TryExtractEmbeddedTokenJson(trimmed, fields);
        }

        var accessToken = FirstNonEmpty(fields, TokenKeys);
        var userId = FirstNonEmpty(fields, UserIdKeys);

        if (string.IsNullOrWhiteSpace(accessToken))
        {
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
        CancellationToken ct = default,
        Func<SamsungOAuthResult, string>? successHtmlFactory = null)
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
                    const string defaultSuccessHtml =
                        "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Herald Tizen Installer</title></head>" +
                        "<body style=\"font-family:system-ui,sans-serif;max-width:520px;margin:48px auto;padding:0 16px;\">" +
                        "<h1>Samsung Account sign-in received</h1>" +
                        "<p>You may close this browser tab and return to Herald Tizen Installer.</p>" +
                        "</body></html>";

                    var responseHtml = successHtmlFactory?.Invoke(result) ?? defaultSuccessHtml;
                    await WriteResponseAsync(context.Response, 200, responseHtml, "text/html; charset=utf-8")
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

    private static string NormalizePastedCallbackInput(string input)
    {
        var current = input.Trim();
        for (var depth = 0; depth < 3; depth++)
        {
            if (current.Length >= 2 && current[0] == '"' && current[^1] == '"')
            {
                try
                {
                    var unwrapped = JsonSerializer.Deserialize<string>(current);
                    if (!string.IsNullOrWhiteSpace(unwrapped) && !string.Equals(unwrapped, current, StringComparison.Ordinal))
                    {
                        current = unwrapped.Trim();
                        continue;
                    }
                }
                catch (JsonException)
                {
                    // Not a JSON string literal; proceed with original text.
                }
            }

            if (TryExtractFromCurlCommand(current, out var curlBody))
            {
                current = curlBody.Trim();
                continue;
            }

            if (TryExtractFromPowerShellCommand(current, out var psBody))
            {
                current = psBody.Trim();
                continue;
            }

            if (TryExtractFromFetchSnippet(current, out var fetchBody))
            {
                current = fetchBody.Trim();
                continue;
            }

            if (TryExtractFromRawHttpRequest(current, out var rawHttpPayload))
            {
                current = rawHttpPayload.Trim();
                continue;
            }

            break;
        }

        return current;
    }

    private static bool IsBareCallbackUrl(string input)
    {
        if (!input.StartsWith("http://", StringComparison.OrdinalIgnoreCase) &&
            !input.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }

        if (input.IndexOfAny(['\r', '\n', ' ', '\t']) >= 0)
        {
            return false;
        }

        if (!Uri.TryCreate(input, UriKind.Absolute, out var uri))
        {
            return false;
        }

        var query = uri.Query.TrimStart('?');
        var fragment = uri.Fragment.TrimStart('#');
        if (!string.IsNullOrWhiteSpace(query) || !string.IsNullOrWhiteSpace(fragment))
        {
            return false;
        }

        var isCallbackPath = uri.AbsolutePath.TrimEnd('/').Equals("/signin/callback", StringComparison.OrdinalIgnoreCase);
        var isCallbackPortLoopback = uri.Port == 4794 &&
            (string.Equals(uri.Host, "localhost", StringComparison.OrdinalIgnoreCase) ||
             SamsungCertEndpoints.IsLoopbackHost(uri.Host));

        return isCallbackPath || isCallbackPortLoopback;
    }

    private static bool TryExtractFromCurlCommand(string input, out string extracted)
    {
        extracted = string.Empty;
        if (!input.StartsWith("curl ", StringComparison.OrdinalIgnoreCase) &&
            !input.StartsWith("curl.exe ", StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }

        var isWindowsCmd = input.Contains("^\"", StringComparison.Ordinal) ||
            input.Contains("^&", StringComparison.Ordinal) ||
            input.Contains("^%", StringComparison.Ordinal);

        var joined = isWindowsCmd
            ? input.Replace("^\r\n", " ", StringComparison.Ordinal).Replace("^\n", " ", StringComparison.Ordinal)
            : input.Replace("\\\r\n", " ", StringComparison.Ordinal).Replace("\\\n", " ", StringComparison.Ordinal);

        string[] dataFlags = ["--data-raw", "--data-binary", "--data-urlencode", "--data", "-d"];
        var parts = new List<string>();
        var pos = 0;

        while (pos < joined.Length)
        {
            var matchedIndex = -1;
            var matchedLen = 0;
            foreach (var flag in dataFlags)
            {
                var idx = FindCurlDataFlag(joined, flag, pos);
                if (idx >= 0 && (matchedIndex < 0 || idx < matchedIndex))
                {
                    matchedIndex = idx;
                    matchedLen = flag.Length;
                }
            }

            if (matchedIndex < 0)
            {
                break;
            }

            var valuePos = matchedIndex + matchedLen;
            if (valuePos < joined.Length && joined[valuePos] == '=')
            {
                valuePos++;
            }
            else
            {
                while (valuePos < joined.Length && char.IsWhiteSpace(joined[valuePos]))
                {
                    valuePos++;
                }
            }

            if (valuePos >= joined.Length)
            {
                break;
            }

            if (isWindowsCmd &&
                valuePos + 1 < joined.Length &&
                joined[valuePos] == '^' &&
                joined[valuePos + 1] == '"')
            {
                if (TryReadWindowsCmdCaretQuoted(joined, valuePos, out var val, out var nextPos))
                {
                    parts.Add(val);
                    pos = nextPos;
                    continue;
                }
            }
            else if (TryReadShellQuotedOrToken(joined, valuePos, out var val, out var nextPos))
            {
                parts.Add(isWindowsCmd ? UnescapeWindowsCmdValue(val) : val);
                pos = nextPos;
                continue;
            }

            pos = valuePos + 1;
        }

        if (parts.Count == 0)
        {
            return false;
        }

        extracted = string.Join('&', parts.Where(static p => !string.IsNullOrWhiteSpace(p)));
        return !string.IsNullOrWhiteSpace(extracted);
    }

    private static int FindCurlDataFlag(string text, string flag, int startIndex)
    {
        var idx = startIndex;
        while (idx < text.Length)
        {
            idx = text.IndexOf(flag, idx, StringComparison.Ordinal);
            if (idx < 0)
            {
                return -1;
            }

            var boundaryBefore = idx == 0 || char.IsWhiteSpace(text[idx - 1]);
            var after = idx + flag.Length;
            var boundaryAfter = after < text.Length && (char.IsWhiteSpace(text[after]) || text[after] == '=');
            if (boundaryBefore && boundaryAfter)
            {
                return idx;
            }

            idx++;
        }

        return -1;
    }

    private static bool TryReadWindowsCmdCaretQuoted(string text, int startIndex, out string value, out int nextIndex)
    {
        value = string.Empty;
        nextIndex = startIndex;
        if (startIndex + 1 >= text.Length || text[startIndex] != '^' || text[startIndex + 1] != '"')
        {
            return false;
        }

        var sb = new StringBuilder();
        var i = startIndex + 2;
        while (i < text.Length)
        {
            if (text[i] == '^' && i + 1 < text.Length)
            {
                if (text[i + 1] == '"')
                {
                    // Closing ^" delimiter when followed by end or whitespace; otherwise literal escaped quote.
                    if (i + 2 >= text.Length || char.IsWhiteSpace(text[i + 2]))
                    {
                        value = sb.ToString();
                        nextIndex = i + 2;
                        return true;
                    }
                }

                // Handle ^\^" produced by Chromium for embedded quotes inside cmd ^"...^" strings.
                if (text[i + 1] == '\\' && i + 3 < text.Length && text[i + 2] == '^' && text[i + 3] == '"')
                {
                    sb.Append('"');
                    i += 4;
                    continue;
                }

                sb.Append(text[i + 1]);
                i += 2;
                continue;
            }

            if (text[i] == '%' && i + 1 < text.Length && text[i + 1] == '%')
            {
                sb.Append('%');
                i += 2;
                continue;
            }

            sb.Append(text[i]);
            i++;
        }

        return false;
    }

    private static string UnescapeWindowsCmdValue(string value)
    {
        if (!value.Contains('^', StringComparison.Ordinal) && !value.Contains("%%", StringComparison.Ordinal))
        {
            return value;
        }

        var sb = new StringBuilder(value.Length);
        for (var i = 0; i < value.Length; i++)
        {
            if (value[i] == '^' && i + 1 < value.Length)
            {
                sb.Append(value[i + 1]);
                i++;
            }
            else if (value[i] == '%' && i + 1 < value.Length && value[i + 1] == '%')
            {
                sb.Append('%');
                i++;
            }
            else
            {
                sb.Append(value[i]);
            }
        }

        return sb.ToString();
    }

    private static bool TryReadShellQuotedOrToken(string text, int startIndex, out string value, out int nextIndex)
    {
        value = string.Empty;
        nextIndex = startIndex;
        if (startIndex >= text.Length)
        {
            return false;
        }

        // ANSI-C quoting: $'...'
        if (text[startIndex] == '$' && startIndex + 1 < text.Length && text[startIndex + 1] == '\'')
        {
            var sb = new StringBuilder();
            var i = startIndex + 2;
            while (i < text.Length)
            {
                var ch = text[i];
                if (ch == '\'')
                {
                    value = sb.ToString();
                    nextIndex = i + 1;
                    return true;
                }

                if (ch == '\\' && i + 1 < text.Length)
                {
                    i++;
                    var esc = text[i];
                    sb.Append(esc switch
                    {
                        'n' => '\n',
                        'r' => '\r',
                        't' => '\t',
                        '\\' => '\\',
                        '\'' => '\'',
                        '"' => '"',
                        _ => esc
                    });
                    i++;
                    continue;
                }

                sb.Append(ch);
                i++;
            }

            return false;
        }

        // POSIX single-quoted '...' (supporting '\'' concatenation for embedded single quotes)
        if (text[startIndex] == '\'')
        {
            var sb = new StringBuilder();
            var i = startIndex + 1;
            while (i < text.Length)
            {
                if (text[i] == '\'')
                {
                    if (i + 3 < text.Length && text[i + 1] == '\\' && text[i + 2] == '\'' && text[i + 3] == '\'')
                    {
                        sb.Append('\'');
                        i += 4;
                        continue;
                    }

                    value = sb.ToString();
                    nextIndex = i + 1;
                    return true;
                }

                sb.Append(text[i]);
                i++;
            }

            return false;
        }

        // Double-quoted "..."
        if (text[startIndex] == '"')
        {
            var sb = new StringBuilder();
            var i = startIndex + 1;
            while (i < text.Length)
            {
                if (text[i] == '\\' && i + 1 < text.Length)
                {
                    var next = text[i + 1];
                    if (next is '"' or '\\' or '$' or '`')
                    {
                        sb.Append(next);
                        i += 2;
                        continue;
                    }
                }

                if (text[i] == '"')
                {
                    value = sb.ToString();
                    nextIndex = i + 1;
                    return true;
                }

                sb.Append(text[i]);
                i++;
            }

            return false;
        }

        // Unquoted token
        var end = startIndex;
        while (end < text.Length && !char.IsWhiteSpace(text[end]))
        {
            end++;
        }

        if (end <= startIndex)
        {
            return false;
        }

        value = text[startIndex..end];
        nextIndex = end;
        return true;
    }

    private static bool TryExtractFromPowerShellCommand(string input, out string extracted)
    {
        extracted = string.Empty;
        if (!input.Contains("Invoke-WebRequest", StringComparison.OrdinalIgnoreCase) &&
            !input.Contains("Invoke-RestMethod", StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }

        var bodyIdx = input.IndexOf("-Body", StringComparison.OrdinalIgnoreCase);
        if (bodyIdx < 0)
        {
            return false;
        }

        var pos = bodyIdx + 5;
        while (pos < input.Length && char.IsWhiteSpace(input[pos]))
        {
            pos++;
        }

        if (pos >= input.Length)
        {
            return false;
        }

        var quote = input[pos];
        if (quote is not ('"' or '\''))
        {
            return false;
        }

        var sb = new StringBuilder();
        var i = pos + 1;
        while (i < input.Length)
        {
            if (quote == '"' && input[i] == '`' && i + 1 < input.Length)
            {
                sb.Append(input[i + 1]);
                i += 2;
                continue;
            }

            if (quote == '\'' && input[i] == '\'' && i + 1 < input.Length && input[i + 1] == '\'')
            {
                sb.Append('\'');
                i += 2;
                continue;
            }

            if (input[i] == quote)
            {
                extracted = sb.ToString();
                return !string.IsNullOrWhiteSpace(extracted);
            }

            sb.Append(input[i]);
            i++;
        }

        return false;
    }

    private static bool TryExtractFromFetchSnippet(string input, out string extracted)
    {
        extracted = string.Empty;
        if (!input.Contains("fetch(", StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }

        string[] markers = ["\"body\"", "'body'", "body:"];
        var bodyKeyIdx = -1;
        var afterKey = -1;
        foreach (var marker in markers)
        {
            var idx = input.IndexOf(marker, StringComparison.OrdinalIgnoreCase);
            if (idx >= 0)
            {
                bodyKeyIdx = idx;
                afterKey = idx + marker.Length;
                break;
            }
        }

        if (bodyKeyIdx < 0)
        {
            return false;
        }

        var pos = afterKey;
        while (pos < input.Length && (char.IsWhiteSpace(input[pos]) || input[pos] == ':'))
        {
            pos++;
        }

        if (pos >= input.Length || input[pos] is not ('"' or '\''))
        {
            return false;
        }

        var quote = input[pos];
        if (quote == '"')
        {
            var end = FindJsStringLiteralEnd(input, pos);
            if (end < 0)
            {
                return false;
            }

            var jsonStr = input[pos..end];
            try
            {
                var decoded = JsonSerializer.Deserialize<string>(jsonStr);
                if (!string.IsNullOrWhiteSpace(decoded))
                {
                    extracted = decoded;
                    return true;
                }
            }
            catch (JsonException)
            {
                return false;
            }

            return false;
        }

        var sb = new StringBuilder();
        var i = pos + 1;
        while (i < input.Length)
        {
            if (input[i] == '\\' && i + 1 < input.Length)
            {
                var esc = input[i + 1];
                sb.Append(esc switch
                {
                    'n' => '\n',
                    'r' => '\r',
                    't' => '\t',
                    '\\' => '\\',
                    '\'' => '\'',
                    '"' => '"',
                    _ => esc
                });
                i += 2;
                continue;
            }

            if (input[i] == '\'')
            {
                extracted = sb.ToString();
                return !string.IsNullOrWhiteSpace(extracted);
            }

            sb.Append(input[i]);
            i++;
        }

        return false;
    }

    private static int FindJsStringLiteralEnd(string text, int openQuoteIndex)
    {
        var quote = text[openQuoteIndex];
        var escape = false;
        for (var i = openQuoteIndex + 1; i < text.Length; i++)
        {
            var ch = text[i];
            if (escape)
            {
                escape = false;
                continue;
            }

            if (ch == '\\')
            {
                escape = true;
                continue;
            }

            if (ch == quote)
            {
                return i + 1;
            }
        }

        return -1;
    }

    private static bool TryExtractFromRawHttpRequest(string input, out string extracted)
    {
        extracted = string.Empty;
        var firstNewLine = input.IndexOf('\n');
        if (firstNewLine < 0)
        {
            return false;
        }

        var firstLine = input[..firstNewLine].TrimEnd('\r').Trim();
        if (!firstLine.Contains(" HTTP/", StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }

        if (firstLine.StartsWith("POST ", StringComparison.OrdinalIgnoreCase))
        {
            var sepIdx = input.IndexOf("\r\n\r\n", StringComparison.Ordinal);
            var sepLen = 4;
            if (sepIdx < 0)
            {
                sepIdx = input.IndexOf("\n\n", StringComparison.Ordinal);
                sepLen = 2;
            }

            if (sepIdx >= 0 && sepIdx + sepLen < input.Length)
            {
                var body = input[(sepIdx + sepLen)..].Trim();
                if (!string.IsNullOrWhiteSpace(body))
                {
                    extracted = body;
                    return true;
                }
            }
        }
        else if (firstLine.StartsWith("GET ", StringComparison.OrdinalIgnoreCase))
        {
            var httpIdx = firstLine.IndexOf(" HTTP/", StringComparison.OrdinalIgnoreCase);
            if (httpIdx > 4)
            {
                var target = firstLine[4..httpIdx].Trim();
                var qIdx = target.IndexOf('?');
                if (qIdx >= 0 && qIdx + 1 < target.Length)
                {
                    extracted = target[(qIdx + 1)..];
                    return true;
                }
            }
        }

        return false;
    }

    private static bool TryExtractFromColonLines(string input, Dictionary<string, string> fields)
    {
        if (!input.Contains(':', StringComparison.Ordinal))
        {
            return false;
        }

        var matchedAny = false;
        var lines = input.Split('\n');
        foreach (var rawLine in lines)
        {
            var line = rawLine.Trim();
            if (string.IsNullOrEmpty(line))
            {
                continue;
            }

            var colon = line.IndexOf(':');
            if (colon <= 0 || colon + 1 >= line.Length || line[0] == '"')
            {
                continue;
            }

            var key = line[..colon].Trim();
            if (!IsRecognizedCallbackKey(key))
            {
                continue;
            }

            var val = line[(colon + 1)..].Trim();
            if (val.Length >= 2 && val[0] == '"' && val[^1] == '"')
            {
                try
                {
                    val = JsonSerializer.Deserialize<string>(val) ?? val;
                }
                catch (JsonException)
                {
                    val = val[1..^1];
                }
            }

            if (!string.IsNullOrWhiteSpace(val))
            {
                // Preserve opaque token and JSON values verbatim without percent-decoding `%40` etc.
                fields[key] = val;
                matchedAny = true;
            }
        }

        return matchedAny;
    }

    private static bool IsRecognizedCallbackKey(string key)
    {
        if (string.Equals(key, "code", StringComparison.OrdinalIgnoreCase))
        {
            return true;
        }

        return TokenKeys.Contains(key, StringComparer.OrdinalIgnoreCase) ||
            UserIdKeys.Contains(key, StringComparer.OrdinalIgnoreCase) ||
            EmailKeys.Contains(key, StringComparer.OrdinalIgnoreCase) ||
            ExpiryKeys.Contains(key, StringComparer.OrdinalIgnoreCase) ||
            ErrorKeys.Contains(key, StringComparer.OrdinalIgnoreCase);
    }

    private static void TryExtractEmbeddedTokenJson(string input, Dictionary<string, string> fields)
    {
        var searchFrom = 0;
        while (searchFrom < input.Length)
        {
            var open = input.IndexOf('{', searchFrom);
            if (open < 0)
            {
                return;
            }

            var end = FindBalancedJsonObjectEnd(input, open);
            if (end < 0)
            {
                return;
            }

            var candidate = input[open..end];
            var probe = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            if (TryExtractFromJson(candidate, probe) &&
                (!string.IsNullOrWhiteSpace(FirstNonEmpty(probe, TokenKeys)) ||
                 !string.IsNullOrWhiteSpace(FirstNonEmpty(probe, ErrorKeys))))
            {
                foreach (var kv in probe)
                {
                    fields[kv.Key] = kv.Value;
                }

                return;
            }

            searchFrom = open + 1;
        }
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
            if (!string.IsNullOrWhiteSpace(key))
            {
                // Keep raw `code` un-decoded here so TryExtractJsonCode can distinguish form-space `+`
                // from percent-encoded `%2B` in a single pass without corrupting tokens or `+` emails.
                fields[key] = string.Equals(key, "code", StringComparison.OrdinalIgnoreCase)
                    ? rawValue
                    : DecodePercentSequences(rawValue);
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
        response.Headers["X-Content-Type-Options"] = "nosniff";
        response.Headers["Referrer-Policy"] = "no-referrer";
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
