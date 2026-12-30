using System.Formats.Asn1;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

namespace Herald.TizenInstaller.Signing;

// Also compiled into the Cert project, which does not reference this one.
internal static class CertificateSignature
{
    internal static bool IsIssuedBy(X509Certificate2 child, X509Certificate2 issuer)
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
}
