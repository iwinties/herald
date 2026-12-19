using System.Net;

namespace Herald.TizenInstaller.Cert;

/// <summary>
/// Configurable endpoint set pinning the verified Samsung Certificate Extension 2.0.75 defaults.
/// </summary>
public sealed record SamsungCertEndpoints
{
    public const string DefaultOAuthServiceId = "v285zxnl3h";
    public const string DefaultOAuthRedirectUri = "http://localhost:4794/signin/callback";
    public const string DefaultOAuthAuthorizeBaseUrl = "https://account.samsung.com/mobile/account/check.do";
    public const string DefaultProfileInfoUrl = "https://account.samsung.com/membership/getProfileInfo.do";
    public const string DefaultAuthorCertUrl = "https://svdca.samsungqbe.com/apis/v3/authors";
    public const string DefaultDistributorCertUrl = "https://svdca.samsungqbe.com/apis/v3/distributors";
    public const string DefaultDeviceProfileUrl = "https://svdca.samsungqbe.com/apis/v1/distributors";
    public const string DefaultExtensionInfoUrl = "https://download.tizen.org/sdk/tizenstudio/official/extension_info.xml";

    public static SamsungCertEndpoints Default { get; } = new();

    public string OAuthServiceId { get; init; }
    public string OAuthRedirectUri { get; init; }
    public string OAuthAuthorizeBaseUrl { get; init; }
    public string ProfileInfoUrl { get; init; }
    public string AuthorCertUrl { get; init; }
    public string DistributorCertUrl { get; init; }
    public string DeviceProfileUrl { get; init; }
    public string ExtensionInfoUrl { get; init; }
    public bool AllowInsecureLoopback { get; init; }

    public SamsungCertEndpoints(
        string? oAuthServiceId = null,
        string? oAuthRedirectUri = null,
        string? oAuthAuthorizeBaseUrl = null,
        string? profileInfoUrl = null,
        string? authorCertUrl = null,
        string? distributorCertUrl = null,
        string? extensionInfoUrl = null,
        bool allowInsecureLoopback = false,
        string? deviceProfileUrl = null)
    {
        OAuthServiceId = RequireNonEmpty(oAuthServiceId ?? DefaultOAuthServiceId, nameof(oAuthServiceId));
        OAuthRedirectUri = RequireNonEmpty(oAuthRedirectUri ?? DefaultOAuthRedirectUri, nameof(oAuthRedirectUri));
        OAuthAuthorizeBaseUrl = RequireNonEmpty(oAuthAuthorizeBaseUrl ?? DefaultOAuthAuthorizeBaseUrl, nameof(oAuthAuthorizeBaseUrl));
        ProfileInfoUrl = RequireNonEmpty(profileInfoUrl ?? DefaultProfileInfoUrl, nameof(profileInfoUrl));
        AuthorCertUrl = RequireNonEmpty(authorCertUrl ?? DefaultAuthorCertUrl, nameof(authorCertUrl));
        DistributorCertUrl = RequireNonEmpty(distributorCertUrl ?? DefaultDistributorCertUrl, nameof(distributorCertUrl));
        DeviceProfileUrl = RequireNonEmpty(deviceProfileUrl ?? DefaultDeviceProfileUrl, nameof(deviceProfileUrl));
        ExtensionInfoUrl = RequireNonEmpty(extensionInfoUrl ?? DefaultExtensionInfoUrl, nameof(extensionInfoUrl));
        AllowInsecureLoopback = allowInsecureLoopback;
    }

    public static SamsungCertEndpoints FromEnvironment()
    {
        return new SamsungCertEndpoints(
            oAuthServiceId: GetEnvOrNull("HERALD_SAMSUNG_OAUTH_SERVICE_ID"),
            oAuthRedirectUri: GetEnvOrNull("HERALD_SAMSUNG_OAUTH_REDIRECT_URI"),
            oAuthAuthorizeBaseUrl: GetEnvOrNull("HERALD_SAMSUNG_OAUTH_AUTHORIZE_URL"),
            profileInfoUrl: GetEnvOrNull("HERALD_SAMSUNG_PROFILE_INFO_URL"),
            authorCertUrl: GetEnvOrNull("HERALD_SAMSUNG_AUTHOR_CERT_URL"),
            distributorCertUrl: GetEnvOrNull("HERALD_SAMSUNG_DISTRIBUTOR_CERT_URL"),
            extensionInfoUrl: GetEnvOrNull("HERALD_TIZEN_EXTENSION_INFO_URL"),
            allowInsecureLoopback: false,
            deviceProfileUrl: GetEnvOrNull("HERALD_SAMSUNG_DEVICE_PROFILE_URL"));
    }

    /// <summary>
    /// Creates an <see cref="HttpClient"/> with automatic redirects disabled so credential-bearing
    /// Samsung OAuth/VD CA requests never forward tokens to an unvalidated redirect target.
    /// </summary>
    public static HttpClient CreateSafeHttpClient(TimeSpan? timeout = null)
    {
        var handler = new SocketsHttpHandler
        {
            AllowAutoRedirect = false,
            ConnectTimeout = TimeSpan.FromSeconds(15),
        };
        return new HttpClient(handler, disposeHandler: true)
        {
            Timeout = timeout ?? TimeSpan.FromSeconds(45)
        };
    }

    internal static Uri ValidateRemoteUri(string rawUrl, bool allowInsecureLoopback, string contextName)
    {
        if (string.IsNullOrWhiteSpace(rawUrl) || !Uri.TryCreate(rawUrl.Trim(), UriKind.Absolute, out var uri))
        {
            throw new InvalidOperationException($"{contextName} must be an absolute URL.");
        }

        EnsureSafeRemoteUri(uri, allowInsecureLoopback, contextName);
        return uri;
    }

    internal static void EnsureSafeRemoteUri(Uri uri, bool allowInsecureLoopback, string contextName)
    {
        ArgumentNullException.ThrowIfNull(uri);

        if (string.Equals(uri.Scheme, Uri.UriSchemeHttps, StringComparison.OrdinalIgnoreCase))
        {
            return;
        }

        if (allowInsecureLoopback &&
            string.Equals(uri.Scheme, Uri.UriSchemeHttp, StringComparison.OrdinalIgnoreCase) &&
            IsLoopbackHost(uri.Host))
        {
            return;
        }

        throw new InvalidOperationException(
            $"{contextName} must use HTTPS (got scheme '{uri.Scheme}' for host '{uri.Host}').");
    }

    internal static bool IsLoopbackHost(string host)
    {
        if (string.IsNullOrWhiteSpace(host))
        {
            return false;
        }

        if (string.Equals(host, "127.0.0.1", StringComparison.Ordinal) ||
            string.Equals(host, "::1", StringComparison.Ordinal) ||
            string.Equals(host, "[::1]", StringComparison.Ordinal))
        {
            return true;
        }

        return IPAddress.TryParse(host, out var ip) && IPAddress.IsLoopback(ip);
    }

    private static string RequireNonEmpty(string value, string paramName)
    {
        if (string.IsNullOrWhiteSpace(value))
        {
            throw new ArgumentException("Endpoint value cannot be empty.", paramName);
        }

        return value.Trim();
    }

    private static string? GetEnvOrNull(string name)
    {
        var value = Environment.GetEnvironmentVariable(name);
        return string.IsNullOrWhiteSpace(value) ? null : value.Trim();
    }
}
