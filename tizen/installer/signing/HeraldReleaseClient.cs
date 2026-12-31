using System.Net;
using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace Herald.TizenInstaller.Signing;

public sealed record HeraldTizenReleaseInfo
{
    public required string TagName { get; init; }
    public required string ReleaseName { get; init; }
    public DateTimeOffset? PublishedAtUtc { get; init; }
    public bool IsPrerelease { get; init; }
    public required string AssetName { get; init; }
    public required string TpkDownloadUrl { get; init; }
    public long? AssetSizeBytes { get; init; }
    public string? Sha256AssetName { get; init; }
    public string? Sha256DownloadUrl { get; init; }
    public string? HtmlUrl { get; init; }
}

public sealed class HeraldReleaseClient : IDisposable
{
    public const string DefaultOwner = "iwinties";
    public const string DefaultRepo = "herald";
    public const string DefaultApiBaseUrl = "https://api.github.com";
    public const string UserAgentValue = "Herald-Tizen-Installer";
    public const long MaxDownloadBytes = 134_217_728; // 128 MiB

    private const int MaxMetadataBytes = 4 * 1024 * 1024; // 4 MiB
    private const int MaxSha256SidecarBytes = 16 * 1024; // 16 KiB
    private const int MaxRedirects = 5;

    private static readonly HashSet<string> AllowedDownloadHosts = new(StringComparer.OrdinalIgnoreCase)
    {
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
    };

    private static readonly HashSet<string> AllowedApiHosts = new(StringComparer.OrdinalIgnoreCase)
    {
        "api.github.com",
        "github.com",
    };

    private static readonly Regex RepoSegmentPattern = new(
        @"^[A-Za-z0-9_.-]{1,100}$",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    private static readonly Regex TpkAssetPattern = new(
        @"^(?:HeraldReceiver|herald-tizen)-(?:.*-)?unsigned\.tpk$",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    private static readonly Regex Tizen40AssetPattern = new(
        @"(?:^|[-_])(?:tizen40|api4)(?:[-_.]|$)",
        RegexOptions.Compiled | RegexOptions.CultureInvariant | RegexOptions.IgnoreCase);

    private static readonly Regex Sha256HexPattern = new(
        @"^[0-9a-fA-F]{64}$",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    private readonly HttpClient _httpClient;
    private readonly bool _ownsHttpClient;
    private readonly Uri _apiBaseUri;
    private readonly bool _allowLoopbackHttp;

    public HeraldReleaseClient(
        HttpClient? httpClient = null,
        string? apiBaseUrl = null,
        bool allowLoopbackHttp = false)
    {
        _allowLoopbackHttp = allowLoopbackHttp;
        string rawBase = string.IsNullOrWhiteSpace(apiBaseUrl) ? DefaultApiBaseUrl : apiBaseUrl.Trim().TrimEnd('/');
        if (!Uri.TryCreate(rawBase, UriKind.Absolute, out Uri? parsedBase))
            throw new ArgumentException($"Invalid GitHub API base URL '{rawBase}'.", nameof(apiBaseUrl));

        ValidateApiUri(parsedBase);
        _apiBaseUri = parsedBase;

        if (httpClient is not null)
        {
            _httpClient = httpClient;
            _ownsHttpClient = false;
        }
        else
        {
            var handler = new SocketsHttpHandler
            {
                AllowAutoRedirect = false,
                AutomaticDecompression = DecompressionMethods.GZip | DecompressionMethods.Deflate,
                ConnectTimeout = TimeSpan.FromSeconds(15),
            };
            _httpClient = new HttpClient(handler, disposeHandler: true)
            {
                Timeout = TimeSpan.FromMinutes(5),
            };
            _ownsHttpClient = true;
        }
    }

    public void Dispose()
    {
        if (_ownsHttpClient)
            _httpClient.Dispose();
    }

    public void ValidateDownloadUri(Uri uri)
    {
        ArgumentNullException.ThrowIfNull(uri);
        ValidateUri(uri, "Download", "download", AllowedDownloadHosts, "is not in the GitHub release allowlist");
    }

    private void ValidateUri(Uri uri, string label, string loopbackLabel, HashSet<string> allowedHosts, string hostProblem)
    {
        if (!uri.IsAbsoluteUri)
            throw new InvalidOperationException($"{label} URL must be an absolute URI.");

        if (!string.IsNullOrEmpty(uri.UserInfo))
            throw new InvalidOperationException($"{label} URL must not contain embedded user credentials.");

        if (_allowLoopbackHttp && string.Equals(uri.Host, "127.0.0.1", StringComparison.Ordinal))
        {
            if (uri.Scheme == Uri.UriSchemeHttp || uri.Scheme == Uri.UriSchemeHttps)
                return;

            throw new InvalidOperationException($"Loopback {loopbackLabel} URL must use http or https (got '{uri.Scheme}').");
        }

        if (!string.Equals(uri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase))
            throw new InvalidOperationException($"{label} URL '{uri}' must use HTTPS.");

        if (!allowedHosts.Contains(uri.Host))
            throw new InvalidOperationException($"{label} host '{uri.Host}' {hostProblem}.");
    }

    /// <summary>
    /// Returns <see langword="true"/> if an unsigned release asset filename targets Tizen 4.0–8.x
    /// (e.g. <c>HeraldReceiver-tizen40-unsigned.tpk</c>, <c>HeraldReceiver-0.3.0-tizen40-unsigned.tpk</c>).
    /// </summary>
    public static bool IsTizen40AssetName(string? assetName) =>
        !string.IsNullOrWhiteSpace(assetName) && Tizen40AssetPattern.IsMatch(assetName);

    /// <summary>
    /// Normalizes supported Tizen platform version tokens (e.g. <c>"5.5"</c>, <c>"tizen_5.5"</c>,
    /// <c>"tizen-4.0"</c>) to a dotted numeric version string. Rejects prose or malformed values.
    /// </summary>
    public static bool TryNormalizePlatformVersion(string? raw, out string normalized)
    {
        normalized = string.Empty;
        if (string.IsNullOrWhiteSpace(raw) || raw.Length > 32)
            return false;

        string token = raw.Trim();
        if (token.StartsWith("tizen_", StringComparison.OrdinalIgnoreCase) ||
            token.StartsWith("tizen-", StringComparison.OrdinalIgnoreCase))
        {
            token = token[6..];
        }

        if (token.Length == 0)
            return false;

        string[] segments = token.Split('.');
        if (segments.Length == 0 || segments.Length > 4)
            return false;

        for (int i = 0; i < segments.Length; i++)
        {
            if (segments[i].Length == 0 ||
                !int.TryParse(
                    segments[i],
                    System.Globalization.NumberStyles.None,
                    System.Globalization.CultureInfo.InvariantCulture,
                    out _))
                return false;
        }

        normalized = string.Join(".", segments);
        return true;
    }

    /// <summary>
    /// Returns <see langword="true"/> when a Samsung TV's reported <c>platform_version</c> is in
    /// the Tizen 4.0–8.x range and should receive the ElmSharp <c>tizen40</c> receiver package
    /// instead of the Tizen 9.0+ NUI package.
    /// </summary>
    public static bool PrefersTizen40Package(string? tvPlatformVersion)
    {
        if (!TryNormalizePlatformVersion(tvPlatformVersion, out string normalized))
            return false;

        int dot = normalized.IndexOf('.');
        string majorToken = dot > 0 ? normalized[..dot] : normalized;
        return int.TryParse(
                   majorToken,
                   System.Globalization.NumberStyles.None,
                   System.Globalization.CultureInfo.InvariantCulture,
                   out int major)
               && major >= 4
               && major < 9;
    }

    public async Task<HeraldTizenReleaseInfo> FetchLatestTizenReleaseAsync(
        string owner = DefaultOwner,
        string repo = DefaultRepo,
        string? tag = null,
        CancellationToken ct = default,
        string? targetTvPlatformVersion = null)
    {
        ValidateRepoSegment(owner, nameof(owner));
        ValidateRepoSegment(repo, nameof(repo));
        if (!string.IsNullOrWhiteSpace(targetTvPlatformVersion) &&
            !TryNormalizePlatformVersion(targetTvPlatformVersion, out _))
        {
            throw new InvalidDataException(
                $"Unrecognized TV Tizen platform version '{targetTvPlatformVersion.Trim()}'; cannot select a compatible receiver package.");
        }

        string baseStr = _apiBaseUri.ToString().TrimEnd('/');
        var releasesUri = new Uri($"{baseStr}/repos/{owner}/{repo}/releases");

        using HttpResponseMessage response = await SendGetWithCheckedRedirectsAsync(
            releasesUri,
            validateTarget: ValidateApiUri,
            acceptHeader: "application/vnd.github+json",
            ct: ct).ConfigureAwait(false);

        if (!response.IsSuccessStatusCode)
        {
            throw new HttpRequestException(
                $"GitHub releases API returned HTTP {(int)response.StatusCode} ({response.ReasonPhrase}) for {owner}/{repo}.",
                inner: null,
                statusCode: response.StatusCode);
        }

        byte[] payloadBytes = await ReadResponseBytesBoundedAsync(response, MaxMetadataBytes, ct).ConfigureAwait(false);
        using JsonDocument doc = JsonDocument.Parse(payloadBytes);

        if (doc.RootElement.ValueKind != JsonValueKind.Array)
            throw new InvalidDataException("GitHub releases API response was not a JSON array.");

        string? normalizedTag = string.IsNullOrWhiteSpace(tag) ? null : tag.Trim();

        foreach (JsonElement releaseEl in doc.RootElement.EnumerateArray())
        {
            if (releaseEl.ValueKind != JsonValueKind.Object)
                continue;

            if (TryGetBool(releaseEl, "draft"))
                continue;

            string tagName = TryGetString(releaseEl, "tag_name") ?? string.Empty;
            if (tagName.Length == 0)
                continue;

            if (normalizedTag is not null && !string.Equals(tagName, normalizedTag, StringComparison.Ordinal))
                continue;

            if (!releaseEl.TryGetProperty("assets", out JsonElement assetsEl) ||
                assetsEl.ValueKind != JsonValueKind.Array)
            {
                continue;
            }

            var matchingTpks = new List<(string Name, string Url, long? Size)>();
            var allAssets = new List<(string Name, string Url, long? Size)>();

            foreach (JsonElement assetEl in assetsEl.EnumerateArray())
            {
                if (assetEl.ValueKind != JsonValueKind.Object)
                    continue;

                string name = TryGetString(assetEl, "name") ?? string.Empty;
                string url = TryGetString(assetEl, "browser_download_url") ?? string.Empty;
                long? size = TryGetInt64(assetEl, "size");
                if (name.Length == 0 || url.Length == 0)
                    continue;

                allAssets.Add((name, url, size));
                if (TpkAssetPattern.IsMatch(name))
                {
                    matchingTpks.Add((name, url, size));
                }
            }

            if (matchingTpks.Count == 0)
                continue;

            bool preferTizen40 = PrefersTizen40Package(targetTvPlatformVersion);
            var tpkAsset = preferTizen40
                ? matchingTpks.FirstOrDefault(a => IsTizen40AssetName(a.Name))
                : matchingTpks.FirstOrDefault(a => !IsTizen40AssetName(a.Name));
            if (string.IsNullOrEmpty(tpkAsset.Name))
            {
                if (!string.IsNullOrEmpty(targetTvPlatformVersion))
                {
                    if (!string.IsNullOrEmpty(tag))
                    {
                        string expectedLabel = preferTizen40
                            ? "Tizen 4.0-8.x (*-tizen40-unsigned.tpk)"
                            : "Tizen 9.0+ (*-unsigned.tpk)";
                        throw new InvalidOperationException(
                            $"Release '{tagName}' does not contain a compatible {expectedLabel} package for this TV (Tizen {targetTvPlatformVersion}).");
                    }
                    continue;
                }
                tpkAsset = matchingTpks[0];
            }

            string expectedSidecar = tpkAsset.Name + ".sha256";
            var sidecar = allAssets.FirstOrDefault(a => string.Equals(a.Name, expectedSidecar, StringComparison.Ordinal));
            if (string.IsNullOrEmpty(sidecar.Name))
            {
                sidecar = allAssets.FirstOrDefault(a => string.Equals(a.Name, expectedSidecar, StringComparison.OrdinalIgnoreCase));
            }

            DateTimeOffset? publishedAt = null;
            string? publishedRaw = TryGetString(releaseEl, "published_at");
            if (!string.IsNullOrEmpty(publishedRaw) && DateTimeOffset.TryParse(publishedRaw, out DateTimeOffset parsedDate))
                publishedAt = parsedDate.ToUniversalTime();

            return new HeraldTizenReleaseInfo
            {
                TagName = tagName,
                ReleaseName = TryGetString(releaseEl, "name") ?? tagName,
                PublishedAtUtc = publishedAt,
                IsPrerelease = TryGetBool(releaseEl, "prerelease"),
                AssetName = tpkAsset.Name,
                TpkDownloadUrl = tpkAsset.Url,
                AssetSizeBytes = tpkAsset.Size,
                Sha256AssetName = string.IsNullOrEmpty(sidecar.Name) ? null : sidecar.Name,
                Sha256DownloadUrl = string.IsNullOrEmpty(sidecar.Url) ? null : sidecar.Url,
                HtmlUrl = TryGetString(releaseEl, "html_url"),
            };
        }

        string tagContext = normalizedTag is null ? string.Empty : $" for tag '{normalizedTag}'";
        throw new InvalidDataException(
            $"No non-draft GitHub release containing a matching unsigned Tizen .tpk asset was found in {owner}/{repo}{tagContext}.");
    }

    public async Task<string> DownloadVerifiedTpkAsync(
        HeraldTizenReleaseInfo release,
        string destinationPath,
        string? expectedSha256 = null,
        Action<long, long?>? onProgress = null,
        CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(release);
        if (string.IsNullOrWhiteSpace(destinationPath))
            throw new ArgumentException("Destination path must not be empty.", nameof(destinationPath));

        if (!Uri.TryCreate(release.TpkDownloadUrl, UriKind.Absolute, out Uri? tpkUri))
            throw new InvalidOperationException($"Invalid TPK download URL '{release.TpkDownloadUrl}'.");
        ValidateDownloadUri(tpkUri);

        string expectedHex;
        if (!string.IsNullOrWhiteSpace(expectedSha256))
        {
            expectedHex = NormalizeSha256Hex(expectedSha256);
        }
        else if (!string.IsNullOrWhiteSpace(release.Sha256DownloadUrl))
        {
            if (!Uri.TryCreate(release.Sha256DownloadUrl, UriKind.Absolute, out Uri? shaUri))
                throw new InvalidOperationException($"Invalid SHA-256 sidecar URL '{release.Sha256DownloadUrl}'.");
            ValidateDownloadUri(shaUri);
            expectedHex = await FetchExpectedSha256Async(shaUri, release.AssetName, ct).ConfigureAwait(false);
        }
        else
        {
            throw new InvalidDataException(
                $"Cannot verify '{release.AssetName}': no expected SHA-256 checksum or .sha256 sidecar asset is available.");
        }

        byte[] expectedHashBytes = Convert.FromHexString(expectedHex);

        string fullDestinationPath = Path.GetFullPath(destinationPath);
        string? destinationDir = Path.GetDirectoryName(fullDestinationPath);
        if (!string.IsNullOrEmpty(destinationDir))
            Directory.CreateDirectory(destinationDir);

        string tempPath = Path.Combine(
            destinationDir ?? ".",
            "." + Path.GetFileName(fullDestinationPath) + "." + Guid.NewGuid().ToString("N") + ".download");

        try
        {
            using HttpResponseMessage response = await SendGetWithCheckedRedirectsAsync(
                tpkUri,
                validateTarget: ValidateDownloadUri,
                acceptHeader: "application/octet-stream",
                ct: ct).ConfigureAwait(false);

            if (!response.IsSuccessStatusCode)
            {
                throw new HttpRequestException(
                    $"TPK download failed with HTTP {(int)response.StatusCode} ({response.ReasonPhrase}).",
                    inner: null,
                    statusCode: response.StatusCode);
            }

            long? contentLength = response.Content.Headers.ContentLength;
            if (contentLength.HasValue && contentLength.Value > MaxDownloadBytes)
            {
                throw new InvalidDataException(
                    $"TPK asset Content-Length {contentLength.Value} exceeds maximum allowed {MaxDownloadBytes} bytes.");
            }

            byte[] actualHashBytes;
            using (IncrementalHash sha256 = IncrementalHash.CreateHash(HashAlgorithmName.SHA256))
            using (Stream netStream = await response.Content.ReadAsStreamAsync(ct).ConfigureAwait(false))
            using (var fileStream = new FileStream(
                tempPath,
                FileMode.CreateNew,
                FileAccess.Write,
                FileShare.None,
                bufferSize: 64 * 1024,
                useAsync: true))
            {
                byte[] buffer = new byte[64 * 1024];
                long totalBytes = 0;
                int read;
                while ((read = await netStream.ReadAsync(buffer, ct).ConfigureAwait(false)) > 0)
                {
                    totalBytes += read;
                    if (totalBytes > MaxDownloadBytes)
                    {
                        throw new InvalidDataException(
                            $"TPK download exceeded maximum allowed size of {MaxDownloadBytes} bytes.");
                    }

                    sha256.AppendData(buffer, 0, read);
                    await fileStream.WriteAsync(buffer.AsMemory(0, read), ct).ConfigureAwait(false);
                    onProgress?.Invoke(totalBytes, contentLength);
                }

                if (totalBytes == 0)
                    throw new InvalidDataException($"Downloaded TPK '{release.AssetName}' is empty.");

                await fileStream.FlushAsync(ct).ConfigureAwait(false);
                actualHashBytes = sha256.GetHashAndReset();
            }

            if (!CryptographicOperations.FixedTimeEquals(actualHashBytes, expectedHashBytes))
            {
                string actualHex = Convert.ToHexString(actualHashBytes).ToLowerInvariant();
                throw new InvalidDataException(
                    $"SHA-256 mismatch for '{release.AssetName}': expected {expectedHex}, actual {actualHex}.");
            }

            File.Move(tempPath, fullDestinationPath, overwrite: true);
            return Convert.ToHexString(actualHashBytes).ToLowerInvariant();
        }
        catch
        {
            TryDeleteFile(tempPath);
            throw;
        }
    }

    internal static string ParseSha256Sidecar(string sidecarText, string? expectedAssetName)
    {
        if (string.IsNullOrWhiteSpace(sidecarText))
            throw new InvalidDataException("SHA-256 sidecar content is empty.");

        string[] lines = sidecarText.Split(new[] { '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries);
        string? matchedDigest = null;

        foreach (string rawLine in lines)
        {
            string line = rawLine.Trim();
            if (line.Length == 0 || line.StartsWith('#'))
                continue;

            int wsIndex = line.IndexOfAny(new[] { ' ', '\t' });
            if (wsIndex < 0)
            {
                if (lines.Length == 1 && Sha256HexPattern.IsMatch(line))
                    return line.ToLowerInvariant();

                continue;
            }

            string hashToken = line.Substring(0, wsIndex).Trim();
            string fileToken = line.Substring(wsIndex + 1).Trim().TrimStart('*');
            if (fileToken.StartsWith("./", StringComparison.Ordinal))
                fileToken = fileToken.Substring(2);

            if (!Sha256HexPattern.IsMatch(hashToken))
                continue;

            if (string.IsNullOrEmpty(expectedAssetName) ||
                string.Equals(fileToken, expectedAssetName, StringComparison.Ordinal) ||
                string.Equals(Path.GetFileName(fileToken), expectedAssetName, StringComparison.Ordinal))
            {
                matchedDigest = hashToken.ToLowerInvariant();
                break;
            }
        }

        if (matchedDigest is null)
            throw new InvalidDataException(
                $"SHA-256 sidecar did not contain a valid digest for '{expectedAssetName ?? "<asset>"}'.");

        return matchedDigest;
    }

    private async Task<string> FetchExpectedSha256Async(Uri shaUri, string assetName, CancellationToken ct)
    {
        using HttpResponseMessage response = await SendGetWithCheckedRedirectsAsync(
            shaUri,
            validateTarget: ValidateDownloadUri,
            acceptHeader: "text/plain, application/octet-stream",
            ct: ct).ConfigureAwait(false);

        if (!response.IsSuccessStatusCode)
        {
            throw new HttpRequestException(
                $"SHA-256 sidecar download failed with HTTP {(int)response.StatusCode} ({response.ReasonPhrase}).",
                inner: null,
                statusCode: response.StatusCode);
        }

        byte[] bytes = await ReadResponseBytesBoundedAsync(response, MaxSha256SidecarBytes, ct).ConfigureAwait(false);
        string text = Encoding.UTF8.GetString(bytes);
        return ParseSha256Sidecar(text, assetName);
    }

    private async Task<HttpResponseMessage> SendGetWithCheckedRedirectsAsync(
        Uri initialUri,
        Action<Uri> validateTarget,
        string acceptHeader,
        CancellationToken ct)
    {
        Uri currentUri = initialUri;
        for (int redirectCount = 0; redirectCount <= MaxRedirects; redirectCount++)
        {
            validateTarget(currentUri);

            using var request = new HttpRequestMessage(HttpMethod.Get, currentUri);
            request.Headers.UserAgent.Clear();
            request.Headers.TryAddWithoutValidation("User-Agent", UserAgentValue);
            request.Headers.Accept.Clear();
            request.Headers.TryAddWithoutValidation("Accept", acceptHeader);

            HttpResponseMessage response = await _httpClient
                .SendAsync(request, HttpCompletionOption.ResponseHeadersRead, ct)
                .ConfigureAwait(false);

            // Re-validate final URI in case a caller-injected HttpClient followed redirects internally.
            if (response.RequestMessage?.RequestUri is Uri finalUri)
            {
                try
                {
                    validateTarget(finalUri);
                }
                catch
                {
                    response.Dispose();
                    throw;
                }
            }

            if (IsRedirectStatus(response.StatusCode))
            {
                Uri? location = response.Headers.Location;
                response.Dispose();

                if (location is null)
                    throw new InvalidDataException("HTTP redirect response did not include a Location header.");

                if (redirectCount == MaxRedirects)
                    throw new InvalidOperationException($"Exceeded maximum redirect count ({MaxRedirects}).");

                currentUri = location.IsAbsoluteUri ? location : new Uri(currentUri, location);
                continue;
            }

            return response;
        }

        throw new InvalidOperationException($"Exceeded maximum redirect count ({MaxRedirects}).");
    }

    private void ValidateApiUri(Uri uri) =>
        ValidateUri(uri, "GitHub API", "API", AllowedApiHosts, "is not allowed");

    private static bool IsRedirectStatus(HttpStatusCode status) =>
        status is HttpStatusCode.MovedPermanently
            or HttpStatusCode.Found
            or HttpStatusCode.SeeOther
            or HttpStatusCode.TemporaryRedirect
            or HttpStatusCode.PermanentRedirect;

    private static async Task<byte[]> ReadResponseBytesBoundedAsync(
        HttpResponseMessage response,
        int maxBytes,
        CancellationToken ct)
    {
        long? contentLength = response.Content.Headers.ContentLength;
        if (contentLength.HasValue && contentLength.Value > maxBytes)
            throw new InvalidDataException($"HTTP response size {contentLength.Value} exceeds maximum allowed {maxBytes} bytes.");

        using Stream stream = await response.Content.ReadAsStreamAsync(ct).ConfigureAwait(false);
        using var ms = new MemoryStream();
        byte[] buffer = new byte[16 * 1024];
        int total = 0;
        int read;
        while ((read = await stream.ReadAsync(buffer, ct).ConfigureAwait(false)) > 0)
        {
            total += read;
            if (total > maxBytes)
                throw new InvalidDataException($"HTTP response exceeded maximum allowed {maxBytes} bytes.");

            ms.Write(buffer, 0, read);
        }

        return ms.ToArray();
    }

    private static void ValidateRepoSegment(string value, string paramName)
    {
        if (string.IsNullOrWhiteSpace(value) ||
            value is "." or ".." ||
            !RepoSegmentPattern.IsMatch(value))
        {
            throw new ArgumentException($"Invalid GitHub repository segment '{value}'.", paramName);
        }
    }

    private static string NormalizeSha256Hex(string raw)
    {
        string trimmed = raw.Trim();
        if (trimmed.StartsWith("sha256:", StringComparison.OrdinalIgnoreCase))
            trimmed = trimmed.Substring("sha256:".Length).Trim();

        if (!Sha256HexPattern.IsMatch(trimmed))
            throw new InvalidDataException($"Expected SHA-256 value '{raw}' is not a valid 64-character hex digest.");

        return trimmed.ToLowerInvariant();
    }

    private static string? TryGetString(JsonElement obj, string propertyName) =>
        obj.TryGetProperty(propertyName, out JsonElement prop) && prop.ValueKind == JsonValueKind.String
            ? prop.GetString()
            : null;

    private static bool TryGetBool(JsonElement obj, string propertyName) =>
        obj.TryGetProperty(propertyName, out JsonElement prop) &&
        prop.ValueKind is JsonValueKind.True or JsonValueKind.False &&
        prop.GetBoolean();

    private static long? TryGetInt64(JsonElement obj, string propertyName) =>
        obj.TryGetProperty(propertyName, out JsonElement prop) &&
        prop.ValueKind == JsonValueKind.Number &&
        prop.TryGetInt64(out long value)
            ? value
            : null;

    private static void TryDeleteFile(string path)
    {
        try
        {
            if (File.Exists(path))
                File.Delete(path);
        }
        catch
        {
            // Best-effort cleanup after failure.
        }
    }
}
