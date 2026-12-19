using System.Formats.Asn1;
using System.IO.Compression;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Xml;

namespace Herald.TizenInstaller.Signing;

public sealed record TizenSignatureVerificationResult
{
    public required bool IsValid { get; init; }
    public required IReadOnlyList<string> Errors { get; init; }
    public TizenPackageInfo? PackageInfo { get; init; }
    public string? AuthorSubject { get; init; }
    public string? AuthorThumbprintSha256 { get; init; }
    public DateTimeOffset? AuthorNotBeforeUtc { get; init; }
    public DateTimeOffset? AuthorNotAfterUtc { get; init; }
    public string? DistributorSubject { get; init; }
    public string? DistributorThumbprintSha256 { get; init; }
    public DateTimeOffset? DistributorNotBeforeUtc { get; init; }
    public DateTimeOffset? DistributorNotAfterUtc { get; init; }
    public IReadOnlyList<string> DistributorDuids { get; init; } = Array.Empty<string>();
    public int VerifiedPayloadEntryCount { get; init; }
    public bool CoversExpectedDuid { get; init; }

    /// <summary>
    /// True only when embedded certificates were anchored against an explicit Samsung root trust store.
    /// Offline verification validates embedded-chain cryptographic consistency, key usage, CA constraints,
    /// and DUID SAN coverage only, so this property is <c>false</c>.
    /// </summary>
    public bool SamsungRootTrustVerified { get; init; }
}

/// <summary>
/// Independently verifies W3C/Tizen XMLDSIG package integrity (<c>author-signature.xml</c> and
/// <c>signature1.xml</c>), prefix-preserving W3C C14N 1.0/1.1 &amp; Exc-C14N digests, RSA-SHA256 /
/// RSA-SHA512 signatures, embedded X.509 certificate chain consistency (offline, without Samsung
/// TV firmware root-trust anchoring), KeyUsage constraints, and optional DUID SAN coverage.
/// </summary>
public static class TizenSignatureVerifier
{
    private const string C14n10Uri = "http://www.w3.org/TR/2001/REC-xml-c14n-20010315";
    private const string Sha512Uri = "http://www.w3.org/2001/04/xmlenc#sha512";
    private const string RsaSha512Uri = "http://www.w3.org/2001/04/xmldsig-more#rsa-sha512";
    private const string SanExtensionOid = "2.5.29.17";
    private const string TizenDeviceIdPrefix = "URN:tizen:deviceid=";
    private const int MaxSignatureXmlBytes = 4 * 1024 * 1024;

    public static TizenSignatureVerificationResult VerifyPackage(
        string packagePath,
        string? expectedDuid = null)
    {
        if (string.IsNullOrWhiteSpace(packagePath))
            throw new ArgumentException("Package path must not be empty.", nameof(packagePath));

        using var stream = File.OpenRead(packagePath);
        return VerifyPackage(stream, expectedDuid);
    }

    public static TizenSignatureVerificationResult VerifyPackage(
        Stream archiveStream,
        string? expectedDuid = null)
    {
        ArgumentNullException.ThrowIfNull(archiveStream);

        var errors = new List<string>();
        TizenPackageInfo? packageInfo = null;
        var entries = new Dictionary<string, byte[]>(StringComparer.Ordinal);

        try
        {
            using var archive = new ZipArchive(archiveStream, ZipArchiveMode.Read, leaveOpen: true);
            packageInfo = TizenPackageInspector.InspectArchive(archive);

            long remaining = TizenPackageInspector.MaxUncompressedBytes;
            foreach (ZipArchiveEntry entry in archive.Entries)
            {
                if (entry.FullName.EndsWith('/'))
                    continue;

                byte[] bytes = TizenPackageInspector.ReadEntryBytesBounded(entry, remaining);
                remaining -= bytes.Length;
                entries[entry.FullName] = bytes;
            }
        }
        catch (InvalidDataException ex)
        {
            return new TizenSignatureVerificationResult
            {
                IsValid = false,
                Errors = new[] { ex.Message },
            };
        }

        var expectedAuthorCovered = new HashSet<string>(StringComparer.Ordinal);
        var expectedDistributorCovered = new HashSet<string>(StringComparer.Ordinal);

        foreach (string path in entries.Keys)
        {
            if (string.Equals(path, TizenXmlDsigSigner.DistributorSignatureFileName, StringComparison.Ordinal))
                continue;

            if (TizenPackageInspector.IsAnySignaturePathIgnoreCase(path) &&
                !string.Equals(path, TizenXmlDsigSigner.AuthorSignatureFileName, StringComparison.Ordinal))
            {
                errors.Add($"Unsupported additional or non-canonical signature file '{path}' found in archive.");
                continue;
            }

            expectedDistributorCovered.Add(path);

            if (!string.Equals(path, TizenXmlDsigSigner.AuthorSignatureFileName, StringComparison.Ordinal))
                expectedAuthorCovered.Add(path);
        }

        SignatureCheckOutcome? authorOutcome = null;
        if (!entries.TryGetValue(TizenXmlDsigSigner.AuthorSignatureFileName, out byte[]? authorSigBytes))
        {
            errors.Add($"Missing required '{TizenXmlDsigSigner.AuthorSignatureFileName}'.");
        }
        else
        {
            authorOutcome = VerifySignatureDocument(
                fileName: TizenXmlDsigSigner.AuthorSignatureFileName,
                xmlBytes: authorSigBytes,
                expectedSignatureId: TizenXmlDsigSigner.AuthorSignatureId,
                expectedRoleUri: TizenXmlDsigSigner.AuthorRoleUri,
                expectedCoveredPaths: expectedAuthorCovered,
                archiveEntries: entries,
                errors: errors);
        }

        SignatureCheckOutcome? distributorOutcome = null;
        if (!entries.TryGetValue(TizenXmlDsigSigner.DistributorSignatureFileName, out byte[]? distributorSigBytes))
        {
            errors.Add($"Missing required '{TizenXmlDsigSigner.DistributorSignatureFileName}'.");
        }
        else
        {
            distributorOutcome = VerifySignatureDocument(
                fileName: TizenXmlDsigSigner.DistributorSignatureFileName,
                xmlBytes: distributorSigBytes,
                expectedSignatureId: TizenXmlDsigSigner.DistributorSignatureId,
                expectedRoleUri: TizenXmlDsigSigner.DistributorRoleUri,
                expectedCoveredPaths: expectedDistributorCovered,
                archiveEntries: entries,
                errors: errors);
        }

        IReadOnlyList<string> distributorDuids = distributorOutcome?.Duids ?? Array.Empty<string>();
        bool coversExpectedDuid = true;
        if (!string.IsNullOrWhiteSpace(expectedDuid))
        {
            string trimmedExpected = expectedDuid.Trim();
            coversExpectedDuid = distributorDuids.Contains(trimmedExpected, StringComparer.Ordinal);
            if (!coversExpectedDuid)
            {
                errors.Add(
                    $"Distributor certificate SAN extension ({SanExtensionOid}) does not contain '{TizenDeviceIdPrefix}{trimmedExpected}'.");
            }
        }

        return new TizenSignatureVerificationResult
        {
            IsValid = errors.Count == 0,
            Errors = errors,
            PackageInfo = packageInfo,
            AuthorSubject = authorOutcome?.LeafSubject,
            AuthorThumbprintSha256 = authorOutcome?.LeafThumbprintSha256,
            AuthorNotBeforeUtc = authorOutcome?.NotBeforeUtc,
            AuthorNotAfterUtc = authorOutcome?.NotAfterUtc,
            DistributorSubject = distributorOutcome?.LeafSubject,
            DistributorThumbprintSha256 = distributorOutcome?.LeafThumbprintSha256,
            DistributorNotBeforeUtc = distributorOutcome?.NotBeforeUtc,
            DistributorNotAfterUtc = distributorOutcome?.NotAfterUtc,
            DistributorDuids = distributorDuids,
            VerifiedPayloadEntryCount = expectedAuthorCovered.Count,
            CoversExpectedDuid = coversExpectedDuid,
        };
    }

    public static IReadOnlyList<string> ExtractDistributorDuids(X509Certificate2 certificate)
    {
        ArgumentNullException.ThrowIfNull(certificate);

        X509Extension? sanExtension = certificate.Extensions[SanExtensionOid];
        if (sanExtension is null || sanExtension.RawData.Length == 0)
            return Array.Empty<string>();

        var duids = new List<string>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var uriTag = new Asn1Tag(TagClass.ContextSpecific, 6, isConstructed: false);

        try
        {
            var reader = new AsnReader(sanExtension.RawData, AsnEncodingRules.DER);
            AsnReader sequence = reader.ReadSequence();
            while (sequence.HasData)
            {
                Asn1Tag tag = sequence.PeekTag();
                if (tag == uriTag)
                {
                    string uriValue = sequence.ReadCharacterString(UniversalTagNumber.IA5String, uriTag);
                    if (uriValue.StartsWith(TizenDeviceIdPrefix, StringComparison.Ordinal))
                    {
                        string duid = uriValue.Substring(TizenDeviceIdPrefix.Length);
                        if (duid.Length > 0 && seen.Add(duid))
                            duids.Add(duid);
                    }
                }
                else
                {
                    sequence.ReadEncodedValue();
                }
            }
        }
        catch (AsnContentException)
        {
            return Array.Empty<string>();
        }

        return duids;
    }

    private static XmlDocument ParseDomSafely(byte[] xmlBytes)
    {
        var settings = new XmlReaderSettings
        {
            DtdProcessing = DtdProcessing.Prohibit,
            XmlResolver = null,
            MaxCharactersFromEntities = 1024,
            MaxCharactersInDocument = MaxSignatureXmlBytes,
        };

        var doc = new XmlDocument
        {
            PreserveWhitespace = true,
            XmlResolver = null,
        };

        using var ms = new MemoryStream(xmlBytes, writable: false);
        using var reader = XmlReader.Create(ms, settings);
        doc.Load(reader);
        return doc;
    }

    private static List<XmlElement> ChildElements(XmlElement parent, string namespaceUri, string localName)
    {
        var result = new List<XmlElement>();
        foreach (XmlNode child in parent.ChildNodes)
        {
            if (child is XmlElement el &&
                string.Equals(el.NamespaceURI, namespaceUri, StringComparison.Ordinal) &&
                string.Equals(el.LocalName, localName, StringComparison.Ordinal))
            {
                result.Add(el);
            }
        }
        return result;
    }

    private static XmlElement? FirstChildElement(XmlElement parent, string namespaceUri, string localName)
    {
        foreach (XmlNode child in parent.ChildNodes)
        {
            if (child is XmlElement el &&
                string.Equals(el.NamespaceURI, namespaceUri, StringComparison.Ordinal) &&
                string.Equals(el.LocalName, localName, StringComparison.Ordinal))
            {
                return el;
            }
        }
        return null;
    }

    private static string? GetAttr(XmlElement element, string localName)
    {
        return element.HasAttribute(localName) ? element.GetAttribute(localName) : null;
    }

    private static SignatureCheckOutcome? VerifySignatureDocument(
        string fileName,
        byte[] xmlBytes,
        string expectedSignatureId,
        string expectedRoleUri,
        HashSet<string> expectedCoveredPaths,
        Dictionary<string, byte[]> archiveEntries,
        List<string> errors)
    {
        if (xmlBytes.Length > MaxSignatureXmlBytes)
        {
            errors.Add($"{fileName}: signature XML exceeds maximum allowed size.");
            return null;
        }

        XmlDocument doc;
        try
        {
            doc = ParseDomSafely(xmlBytes);
        }
        catch (Exception ex) when (ex is XmlException or InvalidOperationException or InvalidDataException)
        {
            errors.Add($"{fileName}: failed to parse XML ({ex.Message}).");
            return null;
        }

        XmlElement? root = doc.DocumentElement;
        if (root is null ||
            !string.Equals(root.NamespaceURI, TizenXmlDsigSigner.XmldsigNs, StringComparison.Ordinal) ||
            !string.Equals(root.LocalName, "Signature", StringComparison.Ordinal))
        {
            errors.Add($"{fileName}: root element must be 'Signature' in '{TizenXmlDsigSigner.XmldsigNs}'.");
            return null;
        }

        if (ContainsXmlBaseAttribute(root))
        {
            errors.Add($"{fileName}: unsupported 'xml:base' attribute is not permitted in Tizen XMLDSIG documents.");
            return null;
        }

        string? actualSigId = GetAttr(root, "Id");
        if (!string.Equals(actualSigId, expectedSignatureId, StringComparison.Ordinal))
            errors.Add($"{fileName}: Signature/@Id must be '{expectedSignatureId}' (got '{actualSigId ?? "<missing>"}').");

        List<XmlElement> signedInfoNodes = ChildElements(root, TizenXmlDsigSigner.XmldsigNs, "SignedInfo");
        if (signedInfoNodes.Count != 1)
        {
            errors.Add($"{fileName}: expected exactly one SignedInfo element (found {signedInfoNodes.Count}).");
            return null;
        }

        XmlElement signedInfo = signedInfoNodes[0];

        string? c14nAlg = FirstChildElement(signedInfo, TizenXmlDsigSigner.XmldsigNs, "CanonicalizationMethod") is XmlElement c14nEl
            ? GetAttr(c14nEl, "Algorithm")
            : null;
        if (!IsSupportedC14nAlgorithm(c14nAlg))
            errors.Add($"{fileName}: unsupported SignedInfo CanonicalizationMethod '{c14nAlg ?? "<missing>"}'.");

        string? sigAlg = FirstChildElement(signedInfo, TizenXmlDsigSigner.XmldsigNs, "SignatureMethod") is XmlElement sigMethodEl
            ? GetAttr(sigMethodEl, "Algorithm")
            : null;
        HashAlgorithmName? sigHashAlg = ResolveSignatureHashAlgorithm(sigAlg);
        if (sigHashAlg is null)
            errors.Add($"{fileName}: unsupported SignatureMethod '{sigAlg ?? "<missing>"}'.");

        var seenRawUris = new HashSet<string>(StringComparer.Ordinal);
        var referencedFilePaths = new HashSet<string>(StringComparer.Ordinal);
        bool sawPropReference = false;

        foreach (XmlElement reference in ChildElements(signedInfo, TizenXmlDsigSigner.XmldsigNs, "Reference"))
        {
            string? uri = GetAttr(reference, "URI");
            if (string.IsNullOrEmpty(uri))
            {
                errors.Add($"{fileName}: Reference element is missing URI attribute.");
                continue;
            }

            if (!seenRawUris.Add(uri))
            {
                errors.Add($"{fileName}: duplicate Reference URI '{uri}'.");
                continue;
            }

            string? digestAlg = FirstChildElement(reference, TizenXmlDsigSigner.XmldsigNs, "DigestMethod") is XmlElement dmEl
                ? GetAttr(dmEl, "Algorithm")
                : null;
            HashAlgorithmName? digestHashAlg = ResolveDigestHashAlgorithm(digestAlg);
            if (digestHashAlg is null)
            {
                errors.Add($"{fileName}: Reference '{uri}' uses unsupported DigestMethod '{digestAlg ?? "<missing>"}'.");
                continue;
            }

            int expectedDigestLen = digestHashAlg.Value == HashAlgorithmName.SHA512 ? 64 : 32;
            string? digestText = FirstChildElement(reference, TizenXmlDsigSigner.XmldsigNs, "DigestValue")?.InnerText;
            if (!TryDecodeDigest(digestText, expectedDigestLen, out byte[] expectedDigest))
            {
                errors.Add($"{fileName}: Reference '{uri}' has an invalid {FormatHashName(digestHashAlg.Value)} DigestValue.");
                continue;
            }

            if (string.Equals(uri, "#prop", StringComparison.Ordinal))
            {
                sawPropReference = true;
                VerifyPropReference(
                    fileName,
                    root,
                    reference,
                    digestHashAlg.Value,
                    expectedDigest,
                    expectedSignatureId,
                    expectedRoleUri,
                    errors);
            }
            else if (uri.StartsWith('#'))
            {
                errors.Add($"{fileName}: unexpected fragment Reference URI '{uri}'.");
            }
            else
            {
                if (FirstChildElement(reference, TizenXmlDsigSigner.XmldsigNs, "Transforms") is not null)
                {
                    errors.Add($"{fileName}: file Reference '{uri}' must not declare XML Transforms.");
                    continue;
                }

                string decodedPath = Uri.UnescapeDataString(uri);
                try
                {
                    TizenPackageInspector.ValidateEntryPath(decodedPath);
                }
                catch (InvalidDataException ex)
                {
                    errors.Add($"{fileName}: Reference URI '{uri}' decodes to unsafe path ({ex.Message}).");
                    continue;
                }

                if (!referencedFilePaths.Add(decodedPath))
                {
                    errors.Add($"{fileName}: multiple References resolve to the same entry '{decodedPath}'.");
                    continue;
                }

                if (!archiveEntries.TryGetValue(decodedPath, out byte[]? entryBytes))
                {
                    errors.Add($"{fileName}: Reference '{decodedPath}' does not exist in archive.");
                    continue;
                }

                byte[] actualDigest = ComputeHash(digestHashAlg.Value, entryBytes);
                if (!CryptographicOperations.FixedTimeEquals(actualDigest, expectedDigest))
                {
                    errors.Add($"{fileName}: {FormatHashName(digestHashAlg.Value)} digest mismatch for '{decodedPath}'.");
                }
            }
        }

        if (!sawPropReference)
            errors.Add($"{fileName}: missing required '#prop' Reference.");

        foreach (string expectedPath in expectedCoveredPaths.OrderBy(p => p, StringComparer.Ordinal))
        {
            if (!referencedFilePaths.Contains(expectedPath))
                errors.Add($"{fileName}: archive entry '{expectedPath}' is not covered by signature.");
        }

        foreach (string referencedPath in referencedFilePaths.OrderBy(p => p, StringComparer.Ordinal))
        {
            if (!expectedCoveredPaths.Contains(referencedPath))
                errors.Add($"{fileName}: unexpected Reference to '{referencedPath}'.");
        }

        List<XmlElement> sigValueElements = ChildElements(root, TizenXmlDsigSigner.XmldsigNs, "SignatureValue");
        byte[]? signatureBytes = null;
        if (sigValueElements.Count != 1 || !TryDecodeBase64(sigValueElements[0].InnerText, out signatureBytes) || signatureBytes.Length == 0)
        {
            errors.Add($"{fileName}: missing or invalid SignatureValue.");
        }

        List<X509Certificate2> certs = ExtractCertificates(fileName, root, errors);
        if (certs.Count == 0)
            return null;

        try
        {
            X509Certificate2 leafCert = certs[0];

            ValidateLeafKeyUsage(fileName, leafCert, errors);

            if (certs.Count < 2)
            {
                errors.Add($"{fileName}: KeyInfo/X509Data must contain both leaf and CA certificate(s).");
            }
            else
            {
                VerifyCertificateChain(fileName, certs, errors);
            }

            if (signatureBytes is not null && IsSupportedC14nAlgorithm(c14nAlg) && sigHashAlg is not null)
            {
                byte[] canonicalSignedInfo = CanonicalizeByAlgorithm(signedInfo, c14nAlg!);
                using RSA? rsaPublic = leafCert.GetRSAPublicKey();
                if (rsaPublic is null)
                {
                    errors.Add($"{fileName}: leaf certificate does not contain an RSA public key.");
                }
                else if (!rsaPublic.VerifyData(
                    canonicalSignedInfo,
                    signatureBytes,
                    sigHashAlg.Value,
                    RSASignaturePadding.Pkcs1))
                {
                    errors.Add($"{fileName}: RSA-{sigHashAlg.Value.Name} SignatureValue verification failed.");
                }
            }

            IReadOnlyList<string> duids = string.Equals(expectedRoleUri, TizenXmlDsigSigner.DistributorRoleUri, StringComparison.Ordinal)
                ? ExtractDistributorDuids(leafCert)
                : Array.Empty<string>();

            string thumbprintSha256 = Convert.ToHexString(SHA256.HashData(leafCert.RawData)).ToLowerInvariant();
            return new SignatureCheckOutcome(
                LeafSubject: leafCert.Subject,
                LeafThumbprintSha256: thumbprintSha256,
                NotBeforeUtc: new DateTimeOffset(leafCert.NotBefore.ToUniversalTime(), TimeSpan.Zero),
                NotAfterUtc: new DateTimeOffset(leafCert.NotAfter.ToUniversalTime(), TimeSpan.Zero),
                Duids: duids);
        }
        finally
        {
            foreach (X509Certificate2 cert in certs)
                cert.Dispose();
        }
    }

    private static bool ContainsXmlBaseAttribute(XmlElement element)
    {
        foreach (XmlAttribute attr in element.Attributes)
        {
            if (string.Equals(attr.NamespaceURI, TizenCanonicalizer.XmlNamespaceUri, StringComparison.Ordinal) &&
                string.Equals(attr.LocalName, "base", StringComparison.Ordinal))
            {
                return true;
            }
        }

        foreach (XmlNode child in element.ChildNodes)
        {
            if (child is XmlElement childEl && ContainsXmlBaseAttribute(childEl))
                return true;
        }

        return false;
    }

    private static void ValidateLeafKeyUsage(string fileName, X509Certificate2 leafCert, List<string> errors)
    {
        X509BasicConstraintsExtension? basicConstraints = leafCert.Extensions
            .OfType<X509BasicConstraintsExtension>()
            .FirstOrDefault();
        if (basicConstraints is not null && basicConstraints.CertificateAuthority)
        {
            errors.Add($"{fileName}: leaf signing certificate must not have BasicConstraints CA=true.");
        }

        X509KeyUsageExtension? keyUsage = leafCert.Extensions
            .OfType<X509KeyUsageExtension>()
            .FirstOrDefault();
        if (keyUsage is not null && (keyUsage.KeyUsages & X509KeyUsageFlags.DigitalSignature) == 0)
        {
            errors.Add($"{fileName}: leaf certificate KeyUsage extension does not permit DigitalSignature.");
        }
    }

    private static void VerifyPropReference(
        string fileName,
        XmlElement signatureRoot,
        XmlElement propReference,
        HashAlgorithmName hashAlg,
        byte[] expectedDigest,
        string expectedSignatureId,
        string expectedRoleUri,
        List<string> errors)
    {
        XmlElement? transformsEl = FirstChildElement(propReference, TizenXmlDsigSigner.XmldsigNs, "Transforms");
        List<XmlElement> transforms = transformsEl is null
            ? new List<XmlElement>()
            : ChildElements(transformsEl, TizenXmlDsigSigner.XmldsigNs, "Transform");

        string transformAlg;
        if (transforms.Count == 0)
        {
            // W3C XMLDSIG allows omitted Transforms on #prop (defaults to Inclusive C14N 1.0).
            transformAlg = C14n10Uri;
        }
        else if (transforms.Count == 1)
        {
            string? declaredAlg = GetAttr(transforms[0], "Algorithm");
            if (!IsSupportedC14nAlgorithm(declaredAlg))
            {
                errors.Add($"{fileName}: '#prop' Reference uses unsupported Transform '{declaredAlg ?? "<missing>"}'.");
                return;
            }
            transformAlg = declaredAlg!;
        }
        else
        {
            errors.Add($"{fileName}: '#prop' Reference must declare at most one canonicalization Transform.");
            return;
        }

        List<XmlElement> propObjects = ChildElements(signatureRoot, TizenXmlDsigSigner.XmldsigNs, "Object")
            .Where(e => string.Equals(GetAttr(e, "Id"), "prop", StringComparison.Ordinal))
            .ToList();

        if (propObjects.Count != 1)
        {
            errors.Add($"{fileName}: expected exactly one Object[@Id='prop'] element (found {propObjects.Count}).");
            return;
        }

        XmlElement propObject = propObjects[0];
        byte[] canonicalProp = CanonicalizeByAlgorithm(propObject, transformAlg);
        byte[] actualPropDigest = ComputeHash(hashAlg, canonicalProp);

        if (!CryptographicOperations.FixedTimeEquals(actualPropDigest, expectedDigest))
            errors.Add($"{fileName}: '#prop' canonical {FormatHashName(hashAlg)} DigestValue mismatch.");

        VerifySignatureProperties(fileName, propObject, expectedSignatureId, expectedRoleUri, errors);
    }

    private static void VerifySignatureProperties(
        string fileName,
        XmlElement propObject,
        string expectedSignatureId,
        string expectedRoleUri,
        List<string> errors)
    {
        XmlElement? sigProps = FirstChildElement(propObject, TizenXmlDsigSigner.XmldsigNs, "SignatureProperties");
        if (sigProps is null)
        {
            errors.Add($"{fileName}: Object[@Id='prop'] is missing SignatureProperties.");
            return;
        }

        string expectedTarget = "#" + expectedSignatureId;
        bool hasProfile = false;
        bool hasRole = false;
        bool hasIdentifier = false;

        foreach (XmlElement prop in ChildElements(sigProps, TizenXmlDsigSigner.XmldsigNs, "SignatureProperty"))
        {
            string? target = GetAttr(prop, "Target");
            if (!string.Equals(target, expectedTarget, StringComparison.Ordinal))
                errors.Add($"{fileName}: SignatureProperty/@Target must be '{expectedTarget}' (got '{target ?? "<missing>"}').");

            XmlElement? profile = FirstChildElement(prop, TizenXmlDsigSigner.XmldsigPropNs, "Profile");
            if (profile is not null)
            {
                string? uri = GetAttr(profile, "URI");
                if (string.Equals(uri, TizenXmlDsigSigner.ProfileUri, StringComparison.Ordinal))
                    hasProfile = true;
                else
                    errors.Add($"{fileName}: unexpected dsp:Profile URI '{uri ?? "<missing>"}'.");
            }

            XmlElement? role = FirstChildElement(prop, TizenXmlDsigSigner.XmldsigPropNs, "Role");
            if (role is not null)
            {
                string? uri = GetAttr(role, "URI");
                if (string.Equals(uri, expectedRoleUri, StringComparison.Ordinal))
                    hasRole = true;
                else
                    errors.Add($"{fileName}: unexpected dsp:Role URI '{uri ?? "<missing>"}' (expected '{expectedRoleUri}').");
            }

            if (FirstChildElement(prop, TizenXmlDsigSigner.XmldsigPropNs, "Identifier") is not null)
                hasIdentifier = true;
        }

        if (!hasProfile)
            errors.Add($"{fileName}: SignatureProperties is missing valid dsp:Profile.");
        if (!hasRole)
            errors.Add($"{fileName}: SignatureProperties is missing valid dsp:Role '{expectedRoleUri}'.");
        if (!hasIdentifier)
            errors.Add($"{fileName}: SignatureProperties is missing dsp:Identifier.");
    }

    private static List<X509Certificate2> ExtractCertificates(
        string fileName,
        XmlElement signatureRoot,
        List<string> errors)
    {
        var certs = new List<X509Certificate2>();
        XmlElement? keyInfo = FirstChildElement(signatureRoot, TizenXmlDsigSigner.XmldsigNs, "KeyInfo");
        XmlElement? x509Data = keyInfo is null
            ? null
            : FirstChildElement(keyInfo, TizenXmlDsigSigner.XmldsigNs, "X509Data");
        if (x509Data is null)
        {
            errors.Add($"{fileName}: missing KeyInfo/X509Data.");
            return certs;
        }

        foreach (XmlElement certElement in ChildElements(x509Data, TizenXmlDsigSigner.XmldsigNs, "X509Certificate"))
        {
            if (!TryDecodeBase64(certElement.InnerText, out byte[] derBytes) || derBytes.Length == 0)
            {
                errors.Add($"{fileName}: invalid base64 in KeyInfo/X509Data/X509Certificate.");
                continue;
            }

            try
            {
                certs.Add(new X509Certificate2(derBytes));
            }
            catch (CryptographicException ex)
            {
                errors.Add($"{fileName}: failed to parse X.509 certificate ({ex.Message}).");
            }
        }

        if (certs.Count == 0)
            errors.Add($"{fileName}: KeyInfo/X509Data contains no valid X509Certificate elements.");

        return certs;
    }

    private static void VerifyCertificateChain(
        string fileName,
        IReadOnlyList<X509Certificate2> certs,
        List<string> errors)
    {
        X509Certificate2 leafCert = certs[0];
        bool duplicateLeafAsCa = true;
        for (int i = 1; i < certs.Count; i++)
        {
            if (!certs[i].RawData.SequenceEqual(leafCert.RawData))
            {
                duplicateLeafAsCa = false;
                break;
            }
        }

        if (duplicateLeafAsCa)
        {
            errors.Add($"{fileName}: X509Data CA certificate must be distinct from the leaf certificate.");
            return;
        }

        using var chain = new X509Chain();
        chain.ChainPolicy.RevocationMode = X509RevocationMode.NoCheck;
        chain.ChainPolicy.TrustMode = X509ChainTrustMode.CustomRootTrust;
        chain.ChainPolicy.VerificationFlags = X509VerificationFlags.NoFlag;
        chain.ChainPolicy.DisableCertificateDownloads = true;

        for (int i = 1; i < certs.Count; i++)
        {
            chain.ChainPolicy.CustomTrustStore.Add(certs[i]);
            chain.ChainPolicy.ExtraStore.Add(certs[i]);
        }

        bool valid = chain.Build(leafCert);
        if (!valid)
        {
            if (!IsValidIncludedIntermediateChain(chain, certs))
            {
                string statusSummary = string.Join(
                    "; ",
                    chain.ChainStatus.Select(s => $"{s.Status}: {s.StatusInformation.Trim()}"));
                errors.Add($"{fileName}: X.509 certificate chain verification failed ({statusSummary}).");
                return;
            }
        }

        if (chain.ChainElements.Count < 2)
        {
            errors.Add($"{fileName}: leaf certificate did not chain to an included CA certificate.");
        }
    }

    private static bool IsValidIncludedIntermediateChain(
        X509Chain chain,
        IReadOnlyList<X509Certificate2> includedCerts)
    {
        if (chain.ChainElements.Count < 2 || chain.ChainStatus.Length == 0)
            return false;

        foreach (X509ChainStatus status in chain.ChainStatus)
        {
            if (status.Status != X509ChainStatusFlags.PartialChain)
                return false;
        }

        X509Certificate2 topCert = chain.ChainElements[chain.ChainElements.Count - 1].Certificate;
        bool topIncludedAsCa = false;
        for (int i = 1; i < includedCerts.Count; i++)
        {
            if (includedCerts[i].RawData.SequenceEqual(topCert.RawData))
            {
                topIncludedAsCa = true;
                break;
            }
        }

        if (!topIncludedAsCa)
            return false;

        if (topCert.IssuerName.RawData.SequenceEqual(topCert.SubjectName.RawData))
            return false;

        DateTime utcNow = DateTime.UtcNow;
        for (int i = 0; i < chain.ChainElements.Count; i++)
        {
            X509ChainElement element = chain.ChainElements[i];
            X509Certificate2 cert = element.Certificate;

            if (utcNow < cert.NotBefore.ToUniversalTime() || utcNow > cert.NotAfter.ToUniversalTime())
                return false;

            bool isTop = i == chain.ChainElements.Count - 1;
            foreach (X509ChainStatus elemStatus in element.ChainElementStatus)
            {
                if (!isTop || elemStatus.Status != X509ChainStatusFlags.PartialChain)
                    return false;
            }

            if (i > 0)
            {
                X509BasicConstraintsExtension? bc = cert.Extensions
                    .OfType<X509BasicConstraintsExtension>()
                    .FirstOrDefault();
                if (bc is null || !bc.CertificateAuthority)
                    return false;

                X509KeyUsageExtension? caKu = cert.Extensions
                    .OfType<X509KeyUsageExtension>()
                    .FirstOrDefault();
                if (caKu is not null && (caKu.KeyUsages & X509KeyUsageFlags.KeyCertSign) == 0)
                    return false;
            }

            if (i < chain.ChainElements.Count - 1)
            {
                X509Certificate2 issuer = chain.ChainElements[i + 1].Certificate;
                if (!VerifyCertificateSignature(cert, issuer))
                    return false;
            }
        }

        return true;
    }

    private static bool VerifyCertificateSignature(X509Certificate2 child, X509Certificate2 issuer)
    {
        if (!child.IssuerName.RawData.SequenceEqual(issuer.SubjectName.RawData))
            return false;

        try
        {
            var reader = new AsnReader(child.RawData, AsnEncodingRules.DER);
            AsnReader certSeq = reader.ReadSequence();
            ReadOnlyMemory<byte> tbsCert = certSeq.ReadEncodedValue();
            AsnReader algSeq = certSeq.ReadSequence();
            string algOid = algSeq.ReadObjectIdentifier();
            byte[] signature = certSeq.ReadBitString(out int unusedBits);
            if (unusedBits != 0)
                return false;

            switch (algOid)
            {
                case "1.2.840.113549.1.1.11": // sha256WithRSAEncryption
                    using (RSA? rsa256 = issuer.GetRSAPublicKey())
                        return rsa256 is not null && rsa256.VerifyData(tbsCert.Span, signature, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
                case "1.2.840.113549.1.1.12": // sha384WithRSAEncryption
                    using (RSA? rsa384 = issuer.GetRSAPublicKey())
                        return rsa384 is not null && rsa384.VerifyData(tbsCert.Span, signature, HashAlgorithmName.SHA384, RSASignaturePadding.Pkcs1);
                case "1.2.840.113549.1.1.13": // sha512WithRSAEncryption
                    using (RSA? rsa512 = issuer.GetRSAPublicKey())
                        return rsa512 is not null && rsa512.VerifyData(tbsCert.Span, signature, HashAlgorithmName.SHA512, RSASignaturePadding.Pkcs1);
                case "1.2.840.113549.1.1.5": // sha1WithRSAEncryption
                    using (RSA? rsa1 = issuer.GetRSAPublicKey())
                        return rsa1 is not null && rsa1.VerifyData(tbsCert.Span, signature, HashAlgorithmName.SHA1, RSASignaturePadding.Pkcs1);
                case "1.2.840.10045.4.3.2": // ecdsa-with-SHA256
                    using (ECDsa? ec256 = issuer.GetECDsaPublicKey())
                        return ec256 is not null && ec256.VerifyData(tbsCert.Span, signature, HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence);
                case "1.2.840.10045.4.3.3": // ecdsa-with-SHA384
                    using (ECDsa? ec384 = issuer.GetECDsaPublicKey())
                        return ec384 is not null && ec384.VerifyData(tbsCert.Span, signature, HashAlgorithmName.SHA384, DSASignatureFormat.Rfc3279DerSequence);
                case "1.2.840.10045.4.3.4": // ecdsa-with-SHA512
                    using (ECDsa? ec512 = issuer.GetECDsaPublicKey())
                        return ec512 is not null && ec512.VerifyData(tbsCert.Span, signature, HashAlgorithmName.SHA512, DSASignatureFormat.Rfc3279DerSequence);
                default:
                    return false;
            }
        }
        catch (Exception ex) when (ex is AsnContentException or CryptographicException)
        {
            return false;
        }
    }

    private static HashAlgorithmName? ResolveSignatureHashAlgorithm(string? algorithm) => algorithm switch
    {
        TizenXmlDsigSigner.RsaSha256Uri => HashAlgorithmName.SHA256,
        RsaSha512Uri => HashAlgorithmName.SHA512,
        _ => null,
    };

    private static HashAlgorithmName? ResolveDigestHashAlgorithm(string? algorithm) => algorithm switch
    {
        TizenXmlDsigSigner.Sha256Uri => HashAlgorithmName.SHA256,
        Sha512Uri => HashAlgorithmName.SHA512,
        _ => null,
    };

    private static string FormatHashName(HashAlgorithmName algorithm) =>
        algorithm == HashAlgorithmName.SHA512 ? "SHA-512" : "SHA-256";

    private static byte[] ComputeHash(HashAlgorithmName algorithm, byte[] data) =>
        algorithm == HashAlgorithmName.SHA512
            ? SHA512.HashData(data)
            : SHA256.HashData(data);

    private static bool IsSupportedC14nAlgorithm(string? algorithm) =>
        string.Equals(algorithm, TizenXmlDsigSigner.ExcC14nUri, StringComparison.Ordinal) ||
        string.Equals(algorithm, TizenXmlDsigSigner.C14n11Uri, StringComparison.Ordinal) ||
        string.Equals(algorithm, C14n10Uri, StringComparison.Ordinal);

    private static byte[] CanonicalizeByAlgorithm(XmlElement element, string algorithm) =>
        string.Equals(algorithm, TizenXmlDsigSigner.ExcC14nUri, StringComparison.Ordinal)
            ? TizenCanonicalizer.CanonicalizeExclusiveBytes(element)
            : TizenCanonicalizer.CanonicalizeInclusiveBytes(
                element,
                c14n11: string.Equals(algorithm, TizenXmlDsigSigner.C14n11Uri, StringComparison.Ordinal));

    private static bool TryDecodeBase64(string? text, out byte[] bytes)
    {
        bytes = Array.Empty<byte>();
        if (string.IsNullOrWhiteSpace(text))
            return false;

        try
        {
            bytes = Convert.FromBase64String(text);
            return true;
        }
        catch (FormatException)
        {
            return false;
        }
    }

    private static bool TryDecodeDigest(string? text, int expectedLength, out byte[] digest)
    {
        if (TryDecodeBase64(text, out digest) && digest.Length == expectedLength)
            return true;

        digest = Array.Empty<byte>();
        return false;
    }

    private sealed record SignatureCheckOutcome(
        string LeafSubject,
        string LeafThumbprintSha256,
        DateTimeOffset NotBeforeUtc,
        DateTimeOffset NotAfterUtc,
        IReadOnlyList<string> Duids);
}
