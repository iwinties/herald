using System.Formats.Asn1;
using System.Net;
using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Xml;
using System.Xml.Linq;

namespace Herald.TizenInstaller.Cert;

public enum SamsungPrivilegeLevel
{
    Public,
    Partner
}

public sealed record AuthorCsrInfo(
    string CommonName,
    string? OrganizationalUnit = null,
    string? Organization = null,
    string? Locality = null,
    string? StateOrProvince = null,
    string? Country = null);

public sealed class SamsungCertRequestException : HttpRequestException
{
    public string? ErrorCode { get; }
    public TimeSpan? RetryAfter { get; }

    public SamsungCertRequestException(
        string message,
        HttpStatusCode statusCode,
        string? errorCode = null,
        TimeSpan? retryAfter = null,
        Exception? inner = null)
        : base(message, inner, statusCode)
    {
        ErrorCode = errorCode;
        RetryAfter = retryAfter;
    }
}

/// <summary>
/// Generates RSA-2048 PKCS#10 CSRs (including exact ASN.1 uppercase URN:tizen:* SAN URIs),
/// requests signed certificates from Samsung VD CA endpoints, and packs encrypted PKCS#12 chains.
/// </summary>
public sealed partial class SamsungCertClient
{
    public const int MaxDuids = 50;
    public const string EmailAddressOid = "1.2.840.113549.1.9.1";
    public const string SubjectAltNameOid = "2.5.29.17";
    public const string PackageIdSanValue = "URN:tizen:packageid=";
    public const string DeviceIdSanPrefix = "URN:tizen:deviceid=";

    private const int RsaKeySizeBits = 2048;
    private const int MaxResponseBytes = 1024 * 1024;

    private readonly HttpClient _http;
    private readonly SamsungCertEndpoints _endpoints;

    public SamsungCertClient(HttpClient http, SamsungCertEndpoints? endpoints = null)
    {
        ArgumentNullException.ThrowIfNull(http);
        _http = http;
        _endpoints = endpoints ?? SamsungCertEndpoints.Default;
    }

    public static IReadOnlyList<string> ValidateDuids(IEnumerable<string> duids)
    {
        ArgumentNullException.ThrowIfNull(duids);

        var seen = new HashSet<string>(StringComparer.Ordinal);
        var ordered = new List<string>();

        foreach (var raw in duids)
        {
            if (string.IsNullOrWhiteSpace(raw))
            {
                throw new ArgumentException("DUID entries cannot be null or whitespace.", nameof(duids));
            }

            var trimmed = raw.Trim();
            if (!DuidRegex().IsMatch(trimmed))
            {
                throw new ArgumentException(
                    $"Invalid Samsung TV DUID '{trimmed}'. Expected 8 to 64 ASCII characters matching [A-Za-z0-9_-].",
                    nameof(duids));
            }

            if (seen.Add(trimmed))
            {
                ordered.Add(trimmed);
            }
        }

        if (ordered.Count == 0)
        {
            throw new ArgumentOutOfRangeException(nameof(duids), 0, "At least 1 Samsung TV DUID is required.");
        }

        if (ordered.Count > MaxDuids)
        {
            throw new ArgumentOutOfRangeException(
                nameof(duids),
                ordered.Count,
                $"Samsung distributor certificates support at most {MaxDuids} TV DUIDs (got {ordered.Count}).");
        }

        return ordered;
    }

    public static (RSA RsaKey, string CsrPem) CreateAuthorCsr(AuthorCsrInfo info)
    {
        ArgumentNullException.ThrowIfNull(info);
        if (string.IsNullOrWhiteSpace(info.CommonName))
        {
            throw new ArgumentException("Author CommonName is required.", nameof(info));
        }

        var dnBuilder = new X500DistinguishedNameBuilder();
        dnBuilder.AddCommonName(info.CommonName.Trim());

        if (!string.IsNullOrWhiteSpace(info.OrganizationalUnit))
        {
            dnBuilder.AddOrganizationalUnitName(info.OrganizationalUnit.Trim());
        }

        if (!string.IsNullOrWhiteSpace(info.Organization))
        {
            dnBuilder.AddOrganizationName(info.Organization.Trim());
        }

        if (!string.IsNullOrWhiteSpace(info.Locality))
        {
            dnBuilder.AddLocalityName(info.Locality.Trim());
        }

        if (!string.IsNullOrWhiteSpace(info.StateOrProvince))
        {
            dnBuilder.AddStateOrProvinceName(info.StateOrProvince.Trim());
        }

        if (!string.IsNullOrWhiteSpace(info.Country))
        {
            dnBuilder.AddCountryOrRegion(info.Country.Trim());
        }

        var rsaKey = RSA.Create(RsaKeySizeBits);
        try
        {
            var request = new CertificateRequest(
                dnBuilder.Build(),
                rsaKey,
                HashAlgorithmName.SHA512,
                RSASignaturePadding.Pkcs1);

            var der = request.CreateSigningRequest();
            var pem = PemEncoding.WriteString("CERTIFICATE REQUEST", der);
            return (rsaKey, pem);
        }
        catch
        {
            rsaKey.Dispose();
            throw;
        }
    }

    public static (RSA RsaKey, string CsrPem) CreateDistributorCsr(string email, IReadOnlyList<string> duids)
    {
        var validEmail = ValidateEmail(email);
        var validDuids = ValidateDuids(duids);

        var dnBuilder = new X500DistinguishedNameBuilder();
        dnBuilder.AddCommonName("TizenSDK");
        dnBuilder.Add(EmailAddressOid, validEmail, UniversalTagNumber.IA5String);

        var rsaKey = RSA.Create(RsaKeySizeBits);
        try
        {
            var request = new CertificateRequest(
                dnBuilder.Build(),
                rsaKey,
                HashAlgorithmName.SHA512,
                RSASignaturePadding.Pkcs1);

            // Encode SubjectAltName directly in DER so uppercase "URN:tizen:*" schemes
            // are preserved verbatim without System.Uri lowercasing the scheme.
            var sanDer = EncodeDistributorSanExtension(validDuids);
            request.CertificateExtensions.Add(
                new X509Extension(new Oid(SubjectAltNameOid), sanDer, critical: false));

            var der = request.CreateSigningRequest();
            var pem = PemEncoding.WriteString("CERTIFICATE REQUEST", der);
            return (rsaKey, pem);
        }
        catch
        {
            rsaKey.Dispose();
            throw;
        }
    }

    public static byte[] EncodeDistributorSanExtension(IReadOnlyList<string> validDuids)
    {
        var writer = new AsnWriter(AsnEncodingRules.DER);
        var uriTag = new Asn1Tag(TagClass.ContextSpecific, 6, isConstructed: false);

        using (writer.PushSequence())
        {
            writer.WriteCharacterString(UniversalTagNumber.IA5String, PackageIdSanValue, uriTag);
            foreach (var duid in validDuids)
            {
                writer.WriteCharacterString(UniversalTagNumber.IA5String, DeviceIdSanPrefix + duid, uriTag);
            }
        }

        return writer.Encode();
    }

    public static IReadOnlyList<string> ReadSanUris(X509Extension sanExtension)
    {
        ArgumentNullException.ThrowIfNull(sanExtension);

        var reader = new AsnReader(sanExtension.RawData, AsnEncodingRules.DER);
        var sequence = reader.ReadSequence();
        reader.ThrowIfNotEmpty();

        var uriTag = new Asn1Tag(TagClass.ContextSpecific, 6, isConstructed: false);
        var uris = new List<string>();
        while (sequence.HasData)
        {
            var tag = sequence.PeekTag();
            if (tag == uriTag)
            {
                uris.Add(sequence.ReadCharacterString(UniversalTagNumber.IA5String, uriTag));
            }
            else
            {
                sequence.ReadEncodedValue();
            }
        }

        return uris;
    }

    public static IReadOnlyList<string> ReadSanUris(X509Certificate2 certificate)
    {
        ArgumentNullException.ThrowIfNull(certificate);
        var ext = certificate.Extensions[SubjectAltNameOid];
        return ext is null ? Array.Empty<string>() : ReadSanUris(ext);
    }

    public static IReadOnlyList<string> ReadCsrSanUris(string csrPem)
    {
        if (string.IsNullOrWhiteSpace(csrPem))
        {
            throw new ArgumentException("CSR PEM is required.", nameof(csrPem));
        }

        var csr = CertificateRequest.LoadSigningRequestPem(
            csrPem,
            HashAlgorithmName.SHA512,
            CertificateRequestLoadOptions.UnsafeLoadCertificateExtensions,
            RSASignaturePadding.Pkcs1);

        var ext = csr.CertificateExtensions.FirstOrDefault(e => e.Oid?.Value == SubjectAltNameOid);
        return ext is null ? Array.Empty<string>() : ReadSanUris(ext);
    }

    public async Task<X509Certificate2> RequestAuthorCertAsync(
        string accessToken,
        string userId,
        string csrPem,
        CancellationToken ct = default)
    {
        ValidateAuthArgs(accessToken, userId, csrPem);
        var uri = SamsungCertEndpoints.ValidateRemoteUri(
            _endpoints.AuthorCertUrl,
            _endpoints.AllowInsecureLoopback,
            nameof(_endpoints.AuthorCertUrl));

        using var multipart = new MultipartFormDataContent();
        AddFormField(multipart, "access_token", accessToken.Trim());
        AddFormField(multipart, "user_id", userId.Trim());
        AddFormField(multipart, "platform", "VD");
        AddCsrFile(multipart, "author.csr", csrPem);

        return await SendCertRequestAsync(uri, multipart, accessToken, "author", ct).ConfigureAwait(false);
    }

    public async Task<X509Certificate2> RequestDistributorCertAsync(
        string accessToken,
        string userId,
        SamsungPrivilegeLevel privilegeLevel,
        string csrPem,
        CancellationToken ct = default)
    {
        ValidateAuthArgs(accessToken, userId, csrPem);
        var uri = SamsungCertEndpoints.ValidateRemoteUri(
            _endpoints.DistributorCertUrl,
            _endpoints.AllowInsecureLoopback,
            nameof(_endpoints.DistributorCertUrl));

        using var multipart = BuildDistributorMultipart(accessToken, userId, privilegeLevel, csrPem);
        return await SendCertRequestAsync(uri, multipart, accessToken, "distributor", ct).ConfigureAwait(false);
    }

    /// <summary>
    /// Requests a Samsung-signed <c>device-profile.xml</c> from Samsung's VD v1 distributors endpoint
    /// using the exact same distributor CSR used for <see cref="RequestDistributorCertAsync"/>.
    /// Required by Tizen 4.0 and earlier TVs (<c>libcert-svc-validator-plugin.so</c> / "Permit to install applications").
    /// </summary>
    public async Task<string> RequestDeviceProfileXmlAsync(
        string accessToken,
        string userId,
        SamsungPrivilegeLevel privilegeLevel,
        string csrPem,
        CancellationToken ct = default)
    {
        ValidateAuthArgs(accessToken, userId, csrPem);
        var uri = SamsungCertEndpoints.ValidateRemoteUri(
            _endpoints.DeviceProfileUrl,
            _endpoints.AllowInsecureLoopback,
            nameof(_endpoints.DeviceProfileUrl));

        using var multipart = BuildDistributorMultipart(accessToken, userId, privilegeLevel, csrPem);
        var responseText = await SendRequestForTextAsync(uri, multipart, accessToken, "device-profile", ct)
            .ConfigureAwait(false);
        return ValidateDeviceProfileXml(responseText);
    }

    public static string ValidateDeviceProfileXml(string xmlText)
    {
        if (string.IsNullOrWhiteSpace(xmlText))
        {
            throw new InvalidDataException("Samsung VD CA returned an empty device-profile.xml response.");
        }

        var trimmed = xmlText.Trim();
        try
        {
            var settings = new XmlReaderSettings
            {
                DtdProcessing = DtdProcessing.Prohibit,
                XmlResolver = null,
                MaxCharactersFromEntities = 1024,
                MaxCharactersInDocument = MaxResponseBytes
            };
            using var sr = new StringReader(trimmed);
            using var reader = XmlReader.Create(sr, settings);
            var doc = XDocument.Load(reader, LoadOptions.None);
            if (doc.Root is null)
            {
                throw new InvalidDataException("Samsung device-profile.xml has no root XML element.");
            }

            bool hasSignature = doc.Descendants().Any(e =>
                string.Equals(e.Name.LocalName, "Signature", StringComparison.OrdinalIgnoreCase));
            bool hasProfileOrCert = doc.Descendants().Any(e =>
                string.Equals(e.Name.LocalName, "Profile", StringComparison.OrdinalIgnoreCase) ||
                string.Equals(e.Name.LocalName, "Certificate", StringComparison.OrdinalIgnoreCase) ||
                string.Equals(e.Name.LocalName, "DistributorSignature", StringComparison.OrdinalIgnoreCase));
            if (!hasSignature || !hasProfileOrCert)
            {
                throw new InvalidDataException(
                    "Samsung device-profile.xml response is missing required <Profile>/<Certificate> or <Signature> elements.");
            }
        }
        catch (InvalidDataException)
        {
            throw;
        }
        catch (Exception ex) when (ex is XmlException or InvalidOperationException)
        {
            throw new InvalidDataException("Samsung VD CA did not return a valid device-profile.xml document.", ex);
        }

        return trimmed;
    }

    private static MultipartFormDataContent BuildDistributorMultipart(
        string accessToken,
        string userId,
        SamsungPrivilegeLevel privilegeLevel,
        string csrPem)
    {
        var privilegeString = privilegeLevel switch
        {
            SamsungPrivilegeLevel.Public => "Public",
            SamsungPrivilegeLevel.Partner => "Partner",
            _ => throw new ArgumentOutOfRangeException(nameof(privilegeLevel), privilegeLevel, "Unsupported privilege level.")
        };

        var multipart = new MultipartFormDataContent();
        AddFormField(multipart, "access_token", accessToken.Trim());
        AddFormField(multipart, "user_id", userId.Trim());
        AddFormField(multipart, "privilege_level", privilegeString);
        AddFormField(multipart, "developer_type", "Individual");
        AddFormField(multipart, "platform", "VD");
        AddCsrFile(multipart, "distributor.csr", csrPem);
        return multipart;
    }

    public static byte[] BuildPkcs12(
        X509Certificate2 leafCert,
        RSA rsaKey,
        X509Certificate2 caCert,
        string passphrase)
    {
        ArgumentNullException.ThrowIfNull(leafCert);
        ArgumentNullException.ThrowIfNull(rsaKey);
        ArgumentNullException.ThrowIfNull(caCert);

        if (string.IsNullOrEmpty(passphrase))
        {
            throw new ArgumentException("PKCS#12 passphrase is required.", nameof(passphrase));
        }

        using var leafWithKey = leafCert.CopyWithPrivateKey(rsaKey);
        var chain = new X509Certificate2Collection
        {
            leafWithKey,
            caCert
        };

        var exported = chain.Export(X509ContentType.Pkcs12, passphrase);
        if (exported is null || exported.Length == 0)
        {
            throw new CryptographicException("Failed to export encrypted PKCS#12 archive.");
        }

        return exported;
    }

    private async Task<X509Certificate2> SendCertRequestAsync(
        Uri endpointUri,
        MultipartFormDataContent multipart,
        string accessToken,
        string certKind,
        CancellationToken ct)
    {
        var responseText = await SendRequestForTextAsync(endpointUri, multipart, accessToken, certKind, ct)
            .ConfigureAwait(false);
        return ParseCertificateResponse(responseText, certKind);
    }

    private async Task<string> SendRequestForTextAsync(
        Uri endpointUri,
        MultipartFormDataContent multipart,
        string accessToken,
        string certKind,
        CancellationToken ct)
    {
        using var request = new HttpRequestMessage(HttpMethod.Post, endpointUri)
        {
            Content = multipart
        };

        using var response = await _http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, ct)
            .ConfigureAwait(false);

        if (response.RequestMessage?.RequestUri is not null)
        {
            SamsungCertEndpoints.EnsureSafeRemoteUri(
                response.RequestMessage.RequestUri,
                _endpoints.AllowInsecureLoopback,
                $"Samsung {certKind} certificate URL");
        }

        var responseText = await ReadBoundedResponseAsync(response.Content, MaxResponseBytes, ct)
            .ConfigureAwait(false);

        if (response.StatusCode == HttpStatusCode.TooManyRequests)
        {
            var retryAfter = response.Headers.RetryAfter?.Delta;
            var (errorCode, detail) = ParseErrorDetails(responseText, accessToken);
            var waitHint = retryAfter.HasValue ? $" Retry after {retryAfter.Value.TotalSeconds:F0}s." : string.Empty;
            var detailSuffix = string.IsNullOrWhiteSpace(detail) ? string.Empty : $" ({detail})";
            throw new SamsungCertRequestException(
                $"Samsung VD CA rate-limited the {certKind} certificate request (HTTP 429).{waitHint}{detailSuffix}",
                response.StatusCode,
                errorCode,
                retryAfter);
        }

        if ((int)response.StatusCode is >= 300 and < 400)
        {
            throw new SamsungCertRequestException(
                $"Samsung VD CA returned unexpected redirect HTTP {(int)response.StatusCode} for {certKind} certificate request; redirects are refused to protect credentials.",
                response.StatusCode);
        }

        if (!response.IsSuccessStatusCode)
        {
            var (errorCode, detail) = ParseErrorDetails(responseText, accessToken);
            var codeSuffix = string.IsNullOrWhiteSpace(errorCode) ? string.Empty : $" [{errorCode}]";
            var detailSuffix = string.IsNullOrWhiteSpace(detail) ? string.Empty : $": {detail}";
            throw new SamsungCertRequestException(
                $"Samsung VD CA rejected the {certKind} certificate request with HTTP {(int)response.StatusCode}{codeSuffix}{detailSuffix}",
                response.StatusCode,
                errorCode);
        }

        return responseText;
    }

    private static X509Certificate2 ParseCertificateResponse(string responseText, string certKind)
    {
        if (string.IsNullOrWhiteSpace(responseText))
        {
            throw new InvalidDataException($"Samsung VD CA returned an empty {certKind} certificate response.");
        }

        var trimmed = responseText.Trim();
        // Inspect JSON envelopes FIRST so escaped newlines ("\n") in JSON-wrapped PEMs are decoded properly.
        if (trimmed.StartsWith('{'))
        {
            try
            {
                using var doc = JsonDocument.Parse(trimmed);
                if (doc.RootElement.ValueKind == JsonValueKind.Object)
                {
                    foreach (var prop in doc.RootElement.EnumerateObject())
                    {
                        if (prop.Value.ValueKind == JsonValueKind.String)
                        {
                            var val = prop.Value.GetString();
                            if (!string.IsNullOrWhiteSpace(val) &&
                                val.Contains("-----BEGIN CERTIFICATE-----", StringComparison.Ordinal))
                            {
                                return X509Certificate2.CreateFromPem(val);
                            }
                        }
                    }
                }
            }
            catch (Exception ex) when (ex is JsonException or CryptographicException)
            {
                throw new InvalidDataException($"Failed to parse JSON {certKind} certificate response from Samsung VD CA.", ex);
            }

            throw new InvalidDataException($"Samsung VD CA JSON response did not contain a PEM X.509 {certKind} certificate.");
        }

        if (trimmed.Contains("-----BEGIN CERTIFICATE-----", StringComparison.Ordinal))
        {
            try
            {
                return X509Certificate2.CreateFromPem(trimmed);
            }
            catch (Exception ex)
            {
                throw new InvalidDataException($"Failed to parse PEM {certKind} certificate from Samsung VD CA.", ex);
            }
        }

        throw new InvalidDataException($"Samsung VD CA did not return a PEM X.509 {certKind} certificate.");
    }

    private static (string? ErrorCode, string? Detail) ParseErrorDetails(string body, string accessToken)
    {
        if (string.IsNullOrWhiteSpace(body))
        {
            return (null, null);
        }

        var trimmed = body.Trim();
        if (trimmed.StartsWith('{'))
        {
            try
            {
                using var doc = JsonDocument.Parse(trimmed);
                if (doc.RootElement.ValueKind == JsonValueKind.Object)
                {
                    string? code = null;
                    string? detail = null;
                    foreach (var prop in doc.RootElement.EnumerateObject())
                    {
                        var val = prop.Value.ValueKind == JsonValueKind.String
                            ? prop.Value.GetString()
                            : prop.Value.GetRawText();

                        if (string.IsNullOrWhiteSpace(val))
                        {
                            continue;
                        }

                        if (code is null &&
                            (prop.Name.Equals("errorCode", StringComparison.OrdinalIgnoreCase) ||
                             prop.Name.Equals("code", StringComparison.OrdinalIgnoreCase) ||
                             prop.Name.Equals("error", StringComparison.OrdinalIgnoreCase)))
                        {
                            code = RedactAndTrim(val, accessToken, 64);
                        }
                        else if (detail is null &&
                                 (prop.Name.Equals("message", StringComparison.OrdinalIgnoreCase) ||
                                  prop.Name.Equals("errorMessage", StringComparison.OrdinalIgnoreCase) ||
                                  prop.Name.Equals("error_description", StringComparison.OrdinalIgnoreCase) ||
                                  prop.Name.Equals("detail", StringComparison.OrdinalIgnoreCase)))
                        {
                            detail = RedactAndTrim(val, accessToken, 240);
                        }
                    }

                    return (code, detail);
                }
            }
            catch (JsonException)
            {
                // Fall back to scrubbed plain text below.
            }
        }

        return (null, RedactAndTrim(trimmed, accessToken, 240));
    }

    private static string RedactAndTrim(string text, string accessToken, int maxLength)
    {
        var scrubbed = text.Replace('\r', ' ').Replace('\n', ' ').Trim();
        if (!string.IsNullOrEmpty(accessToken))
        {
            scrubbed = scrubbed.Replace(accessToken, "[REDACTED]", StringComparison.Ordinal);
        }

        return scrubbed.Length > maxLength ? scrubbed[..maxLength] : scrubbed;
    }

    private static void AddFormField(MultipartFormDataContent multipart, string name, string value)
    {
        var content = new StringContent(value, Encoding.UTF8);
        content.Headers.ContentDisposition = new ContentDispositionHeaderValue("form-data")
        {
            Name = $"\"{name}\""
        };
        multipart.Add(content);
    }

    private static void AddCsrFile(MultipartFormDataContent multipart, string fileName, string csrPem)
    {
        var content = new ByteArrayContent(Encoding.UTF8.GetBytes(csrPem));
        content.Headers.ContentType = new MediaTypeHeaderValue("application/octet-stream");
        content.Headers.ContentDisposition = new ContentDispositionHeaderValue("form-data")
        {
            Name = "\"csr\"",
            FileName = $"\"{fileName}\""
        };
        multipart.Add(content);
    }

    private static void ValidateAuthArgs(string accessToken, string userId, string csrPem)
    {
        if (string.IsNullOrWhiteSpace(accessToken))
        {
            throw new ArgumentException("Samsung OAuth access token is required.", nameof(accessToken));
        }

        if (string.IsNullOrWhiteSpace(userId))
        {
            throw new ArgumentException("Samsung Account user ID is required.", nameof(userId));
        }

        if (string.IsNullOrWhiteSpace(csrPem) ||
            !csrPem.Contains("-----BEGIN CERTIFICATE REQUEST-----", StringComparison.Ordinal))
        {
            throw new ArgumentException("Valid PEM-encoded PKCS#10 CSR is required.", nameof(csrPem));
        }
    }

    private static string ValidateEmail(string email)
    {
        if (string.IsNullOrWhiteSpace(email))
        {
            throw new ArgumentException("Samsung Account email is required for distributor CSR.", nameof(email));
        }

        var trimmed = email.Trim();
        foreach (var ch in trimmed)
        {
            if (ch <= 0x20 || ch > 0x7E)
            {
                throw new ArgumentException("Email must contain printable ASCII characters without whitespace.", nameof(email));
            }
        }

        var atIndex = trimmed.IndexOf('@');
        if (atIndex <= 0 || atIndex != trimmed.LastIndexOf('@') || atIndex == trimmed.Length - 1)
        {
            throw new ArgumentException($"Invalid email address '{trimmed}'.", nameof(email));
        }

        return trimmed;
    }

    private static async Task<string> ReadBoundedResponseAsync(HttpContent content, int maxBytes, CancellationToken ct)
    {
        if (content.Headers.ContentLength is long len && len > maxBytes)
        {
            throw new InvalidDataException($"Samsung VD CA response exceeds maximum allowed size ({maxBytes} bytes).");
        }

        await using var stream = await content.ReadAsStreamAsync(ct).ConfigureAwait(false);
        using var ms = new MemoryStream();
        var buffer = new byte[8192];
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
                throw new InvalidDataException($"Samsung VD CA response exceeds maximum allowed size ({maxBytes} bytes).");
            }

            ms.Write(buffer, 0, read);
        }

        return Encoding.UTF8.GetString(ms.ToArray());
    }

    [GeneratedRegex("^[A-Za-z0-9_-]{8,64}$", RegexOptions.CultureInvariant)]
    private static partial Regex DuidRegex();
}
