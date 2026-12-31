using System.Formats.Asn1;
using System.IO.Compression;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Xml.Linq;
using Herald.TizenInstaller.Signing;

namespace Herald.TizenInstaller.Signing.Tests;

public static class SigningAndReleaseTests
{
    private static readonly UTF8Encoding Utf8NoBom = new(encoderShouldEmitUTF8Identifier: false);

    public static async Task<int> RunAllAsync()
    {
        var tests = new (string Name, Func<Task> Action)[]
        {
            ("Inspect synthetic 7-file Herald .tpk", () => { TestInspectSyntheticHeraldTpk(); return Task.CompletedTask; }),
            ("Inspect synthetic .wgt config.xml", () => { TestInspectSyntheticWgt(); return Task.CompletedTask; }),
            ("TV platform vs package API version compatibility", () => { TestTvVersionCompatibility(); return Task.CompletedTask; }),
            ("Zip safety rejections (zip-slip, leading slash, backslash, symlink, entry cap)", () => { TestZipSafetyRejections(); return Task.CompletedTask; }),
            ("XML canonicalizer inclusive (C14N 1.1) and exclusive (Exc-C14N)", () => { TestCanonicalizerInclusiveAndExclusive(); return Task.CompletedTask; }),
            ("XMLDSIG sign + verify round-trip, determinism, and re-sign", () => { TestSignAndVerifyTpkRoundTripAndDeterminism(); return Task.CompletedTask; }),
            ("XMLDSIG sign + verify with non-self-signed intermediate CA chain", () => { TestSignAndVerifyWithIntermediateCaChain(); return Task.CompletedTask; }),
            ("XMLDSIG sign + verify .wgt round-trip", () => { TestSignAndVerifyWgtRoundTrip(); return Task.CompletedTask; }),
            ("Tamper, missing signature, wrong DUID, lowercase SAN, and keyless PKCS#12 rejections", () => { TestTamperRejections(); return Task.CompletedTask; }),
            ("GitHub Release client valid .tpk + .sha256 download", TestReleaseClientValidDownloadAsync),
            ("GitHub Release client SHA-256 mismatch fails closed with zero leftover files", TestReleaseClientSha256MismatchFailsClosedAsync),
            ("GitHub Release client HTTPS host allowlist and unsafe redirect rejection", TestReleaseClientHostAndRedirectAllowlistAsync),
            ("GitHub Release client dual-TPK auto-selection (Tizen 4.0-8.x vs 9.0+)", TestReleaseClientDualVariantAutoSelectAsync),
            ("H7 & M1 regressions: lexical prefix mutation, inherited xml:lang, extra signature2.xml, and KeyEncipherment-only leaf", () => { TestReviewRegressionsCanonicalizationKeyUsageAndExtraSig(); return Task.CompletedTask; }),
            ("Signed extraEntries injection (res/bootstrap.json) + manifest/signature overwrite rejections", () => { TestSignPackageWithExtraEntriesAndGuards(); return Task.CompletedTask; }),
        };

        int passed = 0;
        foreach (var (name, action) in tests)
        {
            await action().ConfigureAwait(false);
            Console.WriteLine($"PASS [{passed + 1}/{tests.Length}] {name}");
            passed++;
        }

        return passed;
    }

    private static void TestInspectSyntheticHeraldTpk()
    {
        using var temp = new TempDirectory();
        string tpkPath = Path.Combine(temp.Path, "HeraldReceiver-0.3.0-unsigned.tpk");
        CreateSyntheticHeraldTpk(tpkPath);

        TizenPackageInfo info = TizenPackageInspector.InspectArchive(tpkPath);
        AssertEqual(TizenPackageKind.Tpk, info.PackageType, "PackageType");
        AssertEqual("tpk", info.PackageExtension, "PackageExtension");
        AssertEqual("co.tbrkr.herald", info.PackageId, "PackageId");
        AssertEqual("co.tbrkr.herald.tv", info.AppId, "AppId");
        AssertEqual("0.3.0", info.Version, "Version");
        AssertEqual("9.0", info.ApiVersion, "ApiVersion");
        AssertEqual("Herald", info.Label, "Label");
        AssertEqual(7, info.EntryCount, "EntryCount");
        AssertEqual(false, info.HasAuthorSignature, "HasAuthorSignature");
        AssertEqual(false, info.HasDistributorSignature, "HasDistributorSignature");
        AssertEqual(5, info.Privileges.Count, "Privileges.Count");
        AssertTrue(
            info.Privileges.Contains("http://tizen.org/privilege/window.priority.set"),
            "Expected window.priority.set privilege");
        AssertTrue(
            info.Privileges.Contains("http://tizen.org/privilege/internet"),
            "Expected internet privilege");
    }

    private static void TestInspectSyntheticWgt()
    {
        using var temp = new TempDirectory();
        string wgtPath = Path.Combine(temp.Path, "sample-unsigned.wgt");
        CreateSyntheticWgt(wgtPath);

        TizenPackageInfo info = TizenPackageInspector.InspectArchive(wgtPath);
        AssertEqual(TizenPackageKind.Wgt, info.PackageType, "PackageType");
        AssertEqual("wgt", info.PackageExtension, "PackageExtension");
        AssertEqual("SamplePkg1", info.PackageId, "PackageId");
        AssertEqual("SamplePkg1.WebApp", info.AppId, "AppId");
        AssertEqual("1.2.3", info.Version, "Version");
        AssertEqual("6.5", info.ApiVersion, "ApiVersion");
        AssertEqual("Sample TV Widget", info.Label, "Label");
        AssertEqual(2, info.EntryCount, "EntryCount");
        AssertEqual(2, info.Privileges.Count, "Privileges.Count");
        AssertEqual("http://tizen.org/privilege/internet", info.Privileges[0], "First privilege");
        AssertEqual("http://tizen.org/privilege/tv.inputdevice", info.Privileges[1], "Second privilege");
    }

    private static void TestTvVersionCompatibility()
    {
        AssertEqual(TvVersionCompatibility.Compatible, TizenPackageInspector.CheckTvVersionCompatibility("9.0", "9.0"), "9.0 vs 9.0");
        AssertEqual(TvVersionCompatibility.Compatible, TizenPackageInspector.CheckTvVersionCompatibility("10.0", "9.0"), "10.0 vs 9.0");
        AssertEqual(TvVersionCompatibility.Compatible, TizenPackageInspector.CheckTvVersionCompatibility("9.1.2", "9.0"), "9.1.2 vs 9.0");
        AssertEqual(TvVersionCompatibility.TvTooOld, TizenPackageInspector.CheckTvVersionCompatibility("8.0", "9.0"), "8.0 vs 9.0");
        AssertEqual(TvVersionCompatibility.TvTooOld, TizenPackageInspector.CheckTvVersionCompatibility("8.5", "9.0"), "8.5 vs 9.0");
        AssertEqual(TvVersionCompatibility.TvTooOld, TizenPackageInspector.CheckTvVersionCompatibility("9.0", "9.1"), "9.0 vs 9.1");
        AssertEqual(TvVersionCompatibility.Unknown, TizenPackageInspector.CheckTvVersionCompatibility(null, "9.0"), "null vs 9.0");
        AssertEqual(TvVersionCompatibility.Unknown, TizenPackageInspector.CheckTvVersionCompatibility("", "9.0"), "empty vs 9.0");
        AssertEqual(TvVersionCompatibility.Unknown, TizenPackageInspector.CheckTvVersionCompatibility("Tizen 9.0", "9.0"), "non-numeric vs 9.0");
        AssertEqual(TvVersionCompatibility.Unknown, TizenPackageInspector.CheckTvVersionCompatibility("9.0", null), "9.0 vs null");
        AssertEqual(TvVersionCompatibility.Compatible, TizenPackageInspector.CheckTvVersionCompatibility("tizen_5.5", "4.0"), "tizen_5.5 vs 4.0");
        AssertEqual(TvVersionCompatibility.Unknown, TizenPackageInspector.CheckTvVersionCompatibility("5.5 not supported", "4.0"), "numeric-leading prose vs 4.0");
        AssertEqual(TvVersionCompatibility.Unknown, TizenPackageInspector.CheckTvVersionCompatibility("tizen-5.5 invalid version", "4.0"), "prefixed trailing prose vs 4.0");
        AssertEqual(true, HeraldReleaseClient.PrefersTizen40Package("tizen_5.5"), "tizen_5.5 prefers tizen40");
        AssertEqual(false, HeraldReleaseClient.PrefersTizen40Package("5.5 not supported"), "numeric-leading prose does not match tizen40");
        AssertEqual(false, HeraldReleaseClient.PrefersTizen40Package("tizen_9.0"), "tizen_9.0 prefers 9.0");
    }

    private static void TestZipSafetyRejections()
    {
        using var temp = new TempDirectory();

        string zipSlipPath = Path.Combine(temp.Path, "zipslip.tpk");
        CreateRawZip(zipSlipPath, new[]
        {
            ("tizen-manifest.xml", Utf8NoBom.GetBytes(HeraldManifestXml), 0x81A40000u),
            ("../evil", Utf8NoBom.GetBytes("bad"), 0x81A40000u),
        });
        ExpectThrows<InvalidDataException>(() => TizenPackageInspector.InspectArchive(zipSlipPath), "zip-slip inspector");
        TizenSignatureVerificationResult slipVerify = TizenSignatureVerifier.VerifyPackage(zipSlipPath);
        AssertEqual(false, slipVerify.IsValid, "zip-slip verifier IsValid");
        AssertTrue(slipVerify.Errors.Any(e => e.Contains("..", StringComparison.Ordinal)), "zip-slip error message");

        string leadingSlashPath = Path.Combine(temp.Path, "leadingslash.tpk");
        CreateRawZip(leadingSlashPath, new[]
        {
            ("/tizen-manifest.xml", Utf8NoBom.GetBytes(HeraldManifestXml), 0x81A40000u),
        });
        ExpectThrows<InvalidDataException>(() => TizenPackageInspector.InspectArchive(leadingSlashPath), "leading slash");

        string backslashPath = Path.Combine(temp.Path, "backslash.tpk");
        CreateRawZip(backslashPath, new[]
        {
            ("tizen-manifest.xml", Utf8NoBom.GetBytes(HeraldManifestXml), 0x81A40000u),
            (@"bin\Herald.dll", Utf8NoBom.GetBytes("bad"), 0x81A40000u),
        });
        ExpectThrows<InvalidDataException>(() => TizenPackageInspector.InspectArchive(backslashPath), "backslash");

        string symlinkPath = Path.Combine(temp.Path, "symlink.tpk");
        CreateRawZip(symlinkPath, new[]
        {
            ("tizen-manifest.xml", Utf8NoBom.GetBytes(HeraldManifestXml), 0x81A40000u),
            ("bin/link.dll", Utf8NoBom.GetBytes("/etc/passwd"), 0xA1FF0000u),
        });
        ExpectThrows<InvalidDataException>(() => TizenPackageInspector.InspectArchive(symlinkPath), "symlink");

        string tooManyPath = Path.Combine(temp.Path, "toomany.tpk");
        var tooManyEntries = new List<(string, byte[], uint)>(TizenPackageInspector.MaxEntryCount + 1)
        {
            ("tizen-manifest.xml", Utf8NoBom.GetBytes(HeraldManifestXml), 0x81A40000u),
        };
        for (int i = 0; i < TizenPackageInspector.MaxEntryCount; i++)
            tooManyEntries.Add(($"res/f{i:D4}.txt", Array.Empty<byte>(), 0x81A40000u));
        CreateRawZip(tooManyPath, tooManyEntries);
        ExpectThrows<InvalidDataException>(() => TizenPackageInspector.InspectArchive(tooManyPath), "max entry count");
    }

    private static void TestCanonicalizerInclusiveAndExclusive()
    {
        const string xml =
            "<Root xmlns=\"http://www.w3.org/2000/09/xmldsig#\" xmlns:unused=\"urn:example:unused\" z=\"1\" a=\"2\">" +
            "<!-- strip me -->" +
            "<Child b=\"2\" a=\"1\"><Empty/></Child>" +
            "</Root>";

        XDocument doc = XDocument.Parse(xml, LoadOptions.PreserveWhitespace);
        XElement child = doc.Root!.Element(XName.Get("Child", TizenXmlDsigSigner.XmldsigNs))!;

        string inclusive = TizenCanonicalizer.CanonicalizeInclusive(child);
        string expectedInclusive =
            "<Child xmlns=\"http://www.w3.org/2000/09/xmldsig#\" xmlns:unused=\"urn:example:unused\" a=\"1\" b=\"2\">" +
            "<Empty></Empty></Child>";
        AssertEqual(expectedInclusive, inclusive, "Inclusive C14N");

        string exclusive = TizenCanonicalizer.CanonicalizeExclusive(child);
        string expectedExclusive =
            "<Child xmlns=\"http://www.w3.org/2000/09/xmldsig#\" a=\"1\" b=\"2\">" +
            "<Empty></Empty></Child>";
        AssertEqual(expectedExclusive, exclusive, "Exclusive C14N");
    }

    private static void TestSignAndVerifyTpkRoundTripAndDeterminism()
    {
        using var temp = new TempDirectory();
        string unsignedPath = Path.Combine(temp.Path, "HeraldReceiver-0.3.0-unsigned.tpk");
        string signedPathA = Path.Combine(temp.Path, "HeraldReceiver-0.3.0-signed-a.tpk");
        string signedPathB = Path.Combine(temp.Path, "HeraldReceiver-0.3.0-signed-b.tpk");
        CreateSyntheticHeraldTpk(unsignedPath);

        const string pass = "test-keystore-pass";
        byte[] authorP12 = CreateSelfSignedCaAndLeafP12("Herald Test Author", null, pass);
        byte[] distributorP12 = CreateSelfSignedCaAndLeafP12(
            "TizenSDK",
            new[] { "URN:tizen:packageid=", "URN:tizen:deviceid=TESTDUID01", "URN:tizen:deviceid=TESTDUID02" },
            pass);

        TizenPackageInfo signedInfoA = TizenXmlDsigSigner.SignPackage(
            unsignedPath, signedPathA, authorP12, pass, distributorP12, pass);
        TizenPackageInfo signedInfoB = TizenXmlDsigSigner.SignPackage(
            unsignedPath, signedPathB, authorP12, pass, distributorP12, pass);

        AssertEqual(9, signedInfoA.EntryCount, "Signed entry count (7 payload + 2 sigs)");
        AssertEqual(true, signedInfoA.HasAuthorSignature, "Signed HasAuthorSignature");
        AssertEqual(true, signedInfoA.HasDistributorSignature, "Signed HasDistributorSignature");
        AssertEqual(signedInfoA.EntryCount, signedInfoB.EntryCount, "Deterministic entry count");

        byte[] bytesA = File.ReadAllBytes(signedPathA);
        byte[] bytesB = File.ReadAllBytes(signedPathB);
        AssertTrue(bytesA.SequenceEqual(bytesB), "Deterministic signing must produce byte-identical archives");

        // Verify zip entry ordering, forward slashes, Unix 0644 permissions, and XML specifics.
        using (var zip = ZipFile.OpenRead(signedPathA))
        {
            string[] names = zip.Entries.Select(e => e.FullName).ToArray();
            string[] sorted = names.OrderBy(n => n, StringComparer.Ordinal).ToArray();
            AssertTrue(names.SequenceEqual(sorted), "Output zip entries must be sorted with StringComparer.Ordinal");

            foreach (ZipArchiveEntry entry in zip.Entries)
            {
                AssertTrue(!entry.FullName.Contains('\\'), $"Forward slash check: {entry.FullName}");
                uint mode = unchecked((uint)entry.ExternalAttributes) >> 16;
                AssertEqual(0x81A4u, mode, $"Unix 0644 mode for {entry.FullName}");
            }

            string authorXml = ReadZipEntryText(zip, "author-signature.xml");
            AssertTrue(authorXml.Contains("Id=\"AuthorSignature\"", StringComparison.Ordinal), "AuthorSignature Id");
            AssertTrue(authorXml.Contains("URI=\"bin%2FHerald.Receiver.Tizen.dll\"", StringComparison.Ordinal), "Escaped %2F URI");
            AssertTrue(authorXml.Contains("Algorithm=\"http://www.w3.org/2006/12/xml-c14n11\"", StringComparison.Ordinal), "C14N11 transform");
            AssertTrue(authorXml.Contains("http://www.w3.org/ns/widgets-digsig#role-author", StringComparison.Ordinal), "role-author");
            AssertTrue(!authorXml.Contains("URI=\"author-signature.xml\"", StringComparison.Ordinal), "Author sig must not self-reference");

            string distXml = ReadZipEntryText(zip, "signature1.xml");
            AssertTrue(distXml.Contains("Id=\"DistributorSignature\"", StringComparison.Ordinal), "DistributorSignature Id");
            AssertTrue(distXml.Contains("URI=\"author-signature.xml\"", StringComparison.Ordinal), "Distributor sig must cover author-signature.xml");
            AssertTrue(distXml.Contains("http://www.w3.org/ns/widgets-digsig#role-distributor", StringComparison.Ordinal), "role-distributor");
        }

        TizenSignatureVerificationResult verify = TizenSignatureVerifier.VerifyPackage(signedPathA, expectedDuid: "TESTDUID01");
        AssertTrue(verify.IsValid, "VerifyPackage failed: " + string.Join("; ", verify.Errors));
        AssertEqual(0, verify.Errors.Count, "VerifyPackage Errors.Count");
        AssertEqual(true, verify.CoversExpectedDuid, "CoversExpectedDuid");
        AssertEqual(7, verify.VerifiedPayloadEntryCount, "VerifiedPayloadEntryCount");
        AssertEqual(2, verify.DistributorDuids.Count, "DistributorDuids.Count");
        AssertEqual("TESTDUID01", verify.DistributorDuids[0], "First DUID");
        AssertEqual("TESTDUID02", verify.DistributorDuids[1], "Second DUID");

        // Re-signing an already signed archive (even with an extra stale signature2.xml) strips old signatures cleanly.
        string dirtySignedPath = Path.Combine(temp.Path, "dirty-signed.tpk");
        CopyZipWithModification(signedPathA, dirtySignedPath, entries =>
        {
            entries["signature2.xml"] = Utf8NoBom.GetBytes("<stale/>");
        });
        string resignedPath = Path.Combine(temp.Path, "resigned.tpk");
        TizenXmlDsigSigner.SignPackage(dirtySignedPath, resignedPath, authorP12, pass, distributorP12, pass);
        AssertTrue(File.ReadAllBytes(resignedPath).SequenceEqual(bytesA), "Re-signing must strip stale signatures and match fresh signing");
    }

    private static void TestSignAndVerifyWithIntermediateCaChain()
    {
        using var temp = new TempDirectory();
        string unsignedPath = Path.Combine(temp.Path, "herald.tpk");
        string signedPath = Path.Combine(temp.Path, "herald-intermediate.tpk");
        CreateSyntheticHeraldTpk(unsignedPath);

        const string pass = "interm-pass";
        // Simulate real Samsung 2-cert PKCS#12 bundles: [leaf, non-self-signed intermediate CA] without root CA.
        byte[] authorP12 = CreateThreeTierLeafPlusIntermediateP12("Herald Author", null, pass);
        byte[] distributorP12 = CreateThreeTierLeafPlusIntermediateP12(
            "TizenSDK",
            new[] { "URN:tizen:packageid=", "URN:tizen:deviceid=INTERMDUID01" },
            pass);

        TizenXmlDsigSigner.SignPackage(unsignedPath, signedPath, authorP12, pass, distributorP12, pass);
        TizenSignatureVerificationResult verify = TizenSignatureVerifier.VerifyPackage(signedPath, expectedDuid: "INTERMDUID01");
        AssertTrue(verify.IsValid, "Intermediate CA chain verify failed: " + string.Join("; ", verify.Errors));
        AssertEqual(true, verify.CoversExpectedDuid, "Intermediate DUID coverage");

        // Negative check: leaf signed by a rogue key paired with a different intermediate CA bearing the same subject DN must fail.
        byte[] forgedAuthorP12 = CreateForgedLeafWithMismatchedIntermediateP12("Herald Author", pass);
        string forgedPath = Path.Combine(temp.Path, "herald-forged-interm.tpk");
        TizenXmlDsigSigner.SignPackage(unsignedPath, forgedPath, forgedAuthorP12, pass, distributorP12, pass);
        TizenSignatureVerificationResult forgedVerify = TizenSignatureVerifier.VerifyPackage(forgedPath, expectedDuid: "INTERMDUID01");
        AssertEqual(false, forgedVerify.IsValid, "Forged leaf with mismatched intermediate CA must fail verification");
    }

    private static void TestSignPackageWithExtraEntriesAndGuards()
    {
        using var temp = new TempDirectory();
        string unsignedPath = Path.Combine(temp.Path, "herald-unsigned.tpk");
        string signedPath = Path.Combine(temp.Path, "herald-bootstrap-signed.tpk");
        CreateSyntheticHeraldTpk(unsignedPath);

        const string pass = "extra-pass";
        byte[] authorP12 = CreateSelfSignedCaAndLeafP12("Herald Author", null, pass);
        byte[] distributorP12 = CreateSelfSignedCaAndLeafP12(
            "TizenSDK",
            new[] { "URN:tizen:packageid=", "URN:tizen:deviceid=BOOTDUID001" },
            pass);

        string manifestJson = "{\"v\":1,\"hash\":\"" + new string('a', 64) + "\",\"nonce\":\"" + new string('b', 32) + "\",\"issued_at\":1797600000,\"expires_at\":1797600600}";
        byte[] manifestBytes = Utf8NoBom.GetBytes(manifestJson);
        var extras = new Dictionary<string, byte[]>(StringComparer.Ordinal)
        {
            ["res/bootstrap.json"] = manifestBytes
        };

        TizenPackageInfo signedInfo = TizenXmlDsigSigner.SignPackage(
            unsignedPath,
            signedPath,
            authorP12,
            pass,
            distributorP12,
            pass,
            extras);

        AssertEqual(10, signedInfo.EntryCount, "Signed TPK with res/bootstrap.json should have 7 + 1 + 2 = 10 entries");
        TizenSignatureVerificationResult verify = TizenSignatureVerifier.VerifyPackage(signedPath, expectedDuid: "BOOTDUID001");
        AssertTrue(verify.IsValid, "Signed TPK with res/bootstrap.json failed verification: " + string.Join("; ", verify.Errors));
        AssertEqual(8, verify.VerifiedPayloadEntryCount, "Verified payload entries should include res/bootstrap.json");

        using (var zip = ZipFile.OpenRead(signedPath))
        {
            ZipArchiveEntry? entry = zip.GetEntry("res/bootstrap.json");
            AssertTrue(entry is not null, "res/bootstrap.json missing from signed TPK");
            using var reader = new StreamReader(entry!.Open(), Utf8NoBom);
            AssertEqual(manifestJson, reader.ReadToEnd(), "res/bootstrap.json content");
        }

        // Guard checks: manifest overwrite, signature overwrite, path traversal, and empty value must be rejected.
        foreach (string badPath in new[] { "tizen-manifest.xml", "config.xml", "author-signature.xml", "signature1.xml", "../escape.json" })
        {
            bool rejected = false;
            try
            {
                TizenXmlDsigSigner.SignPackage(
                    unsignedPath,
                    Path.Combine(temp.Path, "bad.tpk"),
                    authorP12,
                    pass,
                    distributorP12,
                    pass,
                    new Dictionary<string, byte[]> { [badPath] = manifestBytes });
            }
            catch (Exception ex) when (ex is ArgumentException or InvalidDataException)
            {
                rejected = true;
            }
            AssertTrue(rejected, $"Extra entry '{badPath}' must be rejected");
        }
    }

    private static void TestSignAndVerifyWgtRoundTrip()
    {
        using var temp = new TempDirectory();
        string unsignedPath = Path.Combine(temp.Path, "sample.wgt");
        string signedPath = Path.Combine(temp.Path, "sample-signed.wgt");
        CreateSyntheticWgt(unsignedPath);

        const string pass = "wgt-pass";
        byte[] authorP12 = CreateSelfSignedCaAndLeafP12("Widget Author", null, pass);
        byte[] distributorP12 = CreateSelfSignedCaAndLeafP12(
            "TizenSDK",
            new[] { "URN:tizen:packageid=", "URN:tizen:deviceid=WGTDUID01" },
            pass);

        TizenXmlDsigSigner.SignPackage(unsignedPath, signedPath, authorP12, pass, distributorP12, pass);
        TizenSignatureVerificationResult verify = TizenSignatureVerifier.VerifyPackage(signedPath, expectedDuid: "WGTDUID01");
        AssertTrue(verify.IsValid, "WGT verify failed: " + string.Join("; ", verify.Errors));
        AssertEqual(TizenPackageKind.Wgt, verify.PackageInfo!.PackageType, "Verified WGT PackageType");
        AssertEqual(2, verify.VerifiedPayloadEntryCount, "Verified WGT payload entries");
    }

    private static void TestTamperRejections()
    {
        using var temp = new TempDirectory();
        string unsignedPath = Path.Combine(temp.Path, "HeraldReceiver-0.3.0-unsigned.tpk");
        string signedPath = Path.Combine(temp.Path, "HeraldReceiver-0.3.0-signed.tpk");
        CreateSyntheticHeraldTpk(unsignedPath);

        const string pass = "tamper-pass";
        byte[] authorP12 = CreateSelfSignedCaAndLeafP12("Herald Author", null, pass);
        byte[] distributorP12 = CreateSelfSignedCaAndLeafP12(
            "TizenSDK",
            new[] { "URN:tizen:packageid=", "URN:tizen:deviceid=TESTDUID01" },
            pass);
        TizenXmlDsigSigner.SignPackage(unsignedPath, signedPath, authorP12, pass, distributorP12, pass);

        // 1. Modified DLL byte
        string modifiedDllPath = Path.Combine(temp.Path, "tamper-dll.tpk");
        CopyZipWithModification(signedPath, modifiedDllPath, entries =>
        {
            byte[] dll = entries["bin/Herald.Receiver.Tizen.dll"];
            dll[0] ^= 0xFF;
        });
        TizenSignatureVerificationResult dllRes = TizenSignatureVerifier.VerifyPackage(modifiedDllPath, "TESTDUID01");
        AssertEqual(false, dllRes.IsValid, "Modified DLL must fail verification");
        AssertTrue(dllRes.Errors.Any(e => e.Contains("SHA-256 digest mismatch", StringComparison.Ordinal)), "DLL hash mismatch error");

        // 2. Added extra unsigned file
        string extraFilePath = Path.Combine(temp.Path, "tamper-extra.tpk");
        CopyZipWithModification(signedPath, extraFilePath, entries =>
        {
            entries["res/injected.txt"] = Utf8NoBom.GetBytes("unsigned payload");
        });
        TizenSignatureVerificationResult extraRes = TizenSignatureVerifier.VerifyPackage(extraFilePath, "TESTDUID01");
        AssertEqual(false, extraRes.IsValid, "Extra unsigned file must fail verification");
        AssertTrue(extraRes.Errors.Any(e => e.Contains("not covered by signature", StringComparison.Ordinal)), "Extra file error");

        // 3. Removed author-signature.xml
        string missingAuthorPath = Path.Combine(temp.Path, "tamper-no-author.tpk");
        CopyZipWithModification(signedPath, missingAuthorPath, entries =>
        {
            entries.Remove("author-signature.xml");
        });
        TizenSignatureVerificationResult noAuthorRes = TizenSignatureVerifier.VerifyPackage(missingAuthorPath, "TESTDUID01");
        AssertEqual(false, noAuthorRes.IsValid, "Removed author-signature.xml must fail verification");
        AssertTrue(noAuthorRes.Errors.Any(e => e.Contains("author-signature.xml", StringComparison.Ordinal)), "Missing author sig error");

        // 4. Tampered #prop Object
        string tamperedPropPath = Path.Combine(temp.Path, "tamper-prop.tpk");
        CopyZipWithModification(signedPath, tamperedPropPath, entries =>
        {
            string xml = Utf8NoBom.GetString(entries["author-signature.xml"]);
            xml = xml.Replace("<dsp:Identifier></dsp:Identifier>", "<dsp:Identifier>tampered</dsp:Identifier>", StringComparison.Ordinal);
            xml = xml.Replace("<dsp:Identifier />", "<dsp:Identifier>tampered</dsp:Identifier>", StringComparison.Ordinal);
            entries["author-signature.xml"] = Utf8NoBom.GetBytes(xml);
        });
        TizenSignatureVerificationResult propRes = TizenSignatureVerifier.VerifyPackage(tamperedPropPath, "TESTDUID01");
        AssertEqual(false, propRes.IsValid, "Tampered #prop must fail verification");
        AssertTrue(propRes.Errors.Any(e => e.Contains("#prop", StringComparison.Ordinal)), "#prop mismatch error");

        // 5. Wrong expected DUID
        TizenSignatureVerificationResult wrongDuidRes = TizenSignatureVerifier.VerifyPackage(signedPath, "OTHERDUID99");
        AssertEqual(false, wrongDuidRes.IsValid, "Wrong expectedDuid must fail verification");
        AssertEqual(false, wrongDuidRes.CoversExpectedDuid, "CoversExpectedDuid should be false");

        // 6. Lowercase urn:tizen:deviceid= SAN rejected (Tizen requires uppercase URN:)
        byte[] lowercaseSanP12 = CreateSelfSignedCaAndLeafP12(
            "TizenSDK",
            new[] { "urn:tizen:packageid=", "urn:tizen:deviceid=TESTDUID01" },
            pass);
        string lowercaseSignedPath = Path.Combine(temp.Path, "lowercase-san.tpk");
        TizenXmlDsigSigner.SignPackage(unsignedPath, lowercaseSignedPath, authorP12, pass, lowercaseSanP12, pass);
        TizenSignatureVerificationResult lowerRes = TizenSignatureVerifier.VerifyPackage(lowercaseSignedPath, "TESTDUID01");
        AssertEqual(false, lowerRes.IsValid, "Lowercase urn:tizen:deviceid= must not satisfy expectedDuid");
        AssertEqual(0, lowerRes.DistributorDuids.Count, "Lowercase SAN should not be extracted as valid DUID");

        // 7. PKCS#12 without a signing key fails closed
        byte[] keylessP12 = CreateCertOnlyP12("No Key Cert", pass);
        string keylessOut = Path.Combine(temp.Path, "keyless-out.tpk");
        ExpectThrows<CryptographicException>(
            () => TizenXmlDsigSigner.SignPackage(unsignedPath, keylessOut, keylessP12, pass, distributorP12, pass),
            "Keyless PKCS#12 must fail closed");
    }

    private static async Task TestReleaseClientValidDownloadAsync()
    {
        using var temp = new TempDirectory();
        string sourceTpk = Path.Combine(temp.Path, "source.tpk");
        CreateSyntheticHeraldTpk(sourceTpk);
        byte[] tpkBytes = await File.ReadAllBytesAsync(sourceTpk).ConfigureAwait(false);
        string tpkSha256 = Convert.ToHexString(SHA256.HashData(tpkBytes)).ToLowerInvariant();
        string? observedUserAgent = null;

        await using var server = new LoopbackHttpServer((ctx, baseUrl) =>
        {
            observedUserAgent = ctx.Request.Headers["User-Agent"];
            string path = ctx.Request.Url!.AbsolutePath;
            if (path == "/repos/iwinties/herald/releases")
            {
                string json = JsonSerializer.Serialize(new object[]
                {
                    new
                    {
                        tag_name = "v0.9.9-draft",
                        name = "Draft release (must be skipped)",
                        draft = true,
                        prerelease = false,
                        published_at = "2026-12-18T00:00:00Z",
                        assets = new object[]
                        {
                            new { name = "HeraldReceiver-0.9.9-unsigned.tpk", size = tpkBytes.Length, browser_download_url = $"{baseUrl}/dl/draft.tpk" },
                        },
                    },
                    new
                    {
                        tag_name = "v0.9.5",
                        name = "Android-only release (must be skipped)",
                        draft = false,
                        prerelease = false,
                        published_at = "2026-12-17T00:00:00Z",
                        assets = new object[]
                        {
                            new { name = "Herald-0.9.5.apk", size = 1234, browser_download_url = $"{baseUrl}/dl/herald.apk" },
                        },
                    },
                    new
                    {
                        tag_name = "v0.3.0-tizen",
                        name = "Herald Tizen 0.3.0",
                        draft = false,
                        prerelease = true,
                        published_at = "2026-12-16T12:00:00Z",
                        html_url = "https://github.com/iwinties/herald/releases/tag/v0.3.0-tizen",
                        assets = new object[]
                        {
                            new { name = "HeraldReceiver-0.3.0-unsigned.tpk", size = tpkBytes.Length, browser_download_url = $"{baseUrl}/dl/HeraldReceiver-0.3.0-unsigned.tpk" },
                            new { name = "HeraldReceiver-0.3.0-unsigned.tpk.sha256", size = 100, browser_download_url = $"{baseUrl}/dl/HeraldReceiver-0.3.0-unsigned.tpk.sha256" },
                        },
                    },
                    new
                    {
                        tag_name = "v0.2.0-tizen",
                        name = "Herald Tizen 0.2.0",
                        draft = false,
                        prerelease = false,
                        published_at = "2026-12-10T12:00:00Z",
                        assets = new object[]
                        {
                            new { name = "herald-tizen-0.2.0-unsigned.tpk", size = tpkBytes.Length, browser_download_url = $"{baseUrl}/dl/herald-tizen-0.2.0-unsigned.tpk" },
                        },
                    },
                });
                return (200, "application/json", Utf8NoBom.GetBytes(json), null);
            }

            if (path == "/dl/HeraldReceiver-0.3.0-unsigned.tpk")
                return (200, "application/octet-stream", tpkBytes, null);

            if (path == "/dl/HeraldReceiver-0.3.0-unsigned.tpk.sha256")
                return (200, "text/plain", Utf8NoBom.GetBytes($"{tpkSha256}  HeraldReceiver-0.3.0-unsigned.tpk\n"), null);

            return (404, "text/plain", Utf8NoBom.GetBytes("not found"), null);
        });

        using var client = new HeraldReleaseClient(apiBaseUrl: server.BaseUrl, allowLoopbackHttp: true);
        HeraldTizenReleaseInfo latest = await client.FetchLatestTizenReleaseAsync().ConfigureAwait(false);
        AssertEqual("Herald-Tizen-Installer", observedUserAgent, "User-Agent header");
        AssertEqual("v0.3.0-tizen", latest.TagName, "Selected newest non-draft release");
        AssertEqual("HeraldReceiver-0.3.0-unsigned.tpk", latest.AssetName, "Matched TPK asset name");
        AssertEqual("HeraldReceiver-0.3.0-unsigned.tpk.sha256", latest.Sha256AssetName, "Matched SHA-256 sidecar");

        string destPath = Path.Combine(temp.Path, "downloaded.tpk");
        long lastProgress = 0;
        string verifiedSha = await client.DownloadVerifiedTpkAsync(
            latest,
            destPath,
            onProgress: (read, _) => lastProgress = read).ConfigureAwait(false);

        AssertEqual(tpkSha256, verifiedSha, "Returned verified SHA-256");
        AssertEqual(tpkBytes.Length, lastProgress, "Progress bytes");
        AssertTrue(File.Exists(destPath), "Downloaded TPK exists");
        AssertTrue(File.ReadAllBytes(destPath).SequenceEqual(tpkBytes), "Downloaded bytes exact match");

        TizenPackageInfo downloadedInfo = TizenPackageInspector.InspectArchive(destPath);
        AssertEqual("co.tbrkr.herald", downloadedInfo.PackageId, "Downloaded TPK inspects cleanly");

        // Also confirm tag filtering + herald-tizen-*-unsigned.tpk naming convention.
        HeraldTizenReleaseInfo older = await client.FetchLatestTizenReleaseAsync(tag: "v0.2.0-tizen").ConfigureAwait(false);
        AssertEqual("herald-tizen-0.2.0-unsigned.tpk", older.AssetName, "herald-tizen-* asset match");
    }

    private static async Task TestReleaseClientDualVariantAutoSelectAsync()
    {
        AssertTrue(HeraldReleaseClient.PrefersTizen40Package("4.0"), "4.0 prefers tizen40");
        AssertTrue(HeraldReleaseClient.PrefersTizen40Package("6.5"), "6.5 prefers tizen40");
        AssertTrue(HeraldReleaseClient.PrefersTizen40Package("8.0"), "8.0 prefers tizen40");
        AssertTrue(!HeraldReleaseClient.PrefersTizen40Package("9.0"), "9.0 prefers primary api9");
        AssertTrue(!HeraldReleaseClient.PrefersTizen40Package("10.0"), "10.0 prefers primary api9");
        AssertTrue(!HeraldReleaseClient.PrefersTizen40Package(null), "null prefers primary api9");
        AssertTrue(!HeraldReleaseClient.PrefersTizen40Package("3.0"), "3.0 does not match tizen40");

        AssertTrue(HeraldReleaseClient.IsTizen40AssetName("HeraldReceiver-tizen40-unsigned.tpk"), "HeraldReceiver-tizen40-unsigned.tpk");
        AssertTrue(HeraldReleaseClient.IsTizen40AssetName("HeraldReceiver-0.3.0-tizen40-unsigned.tpk"), "versioned tizen40");
        AssertTrue(!HeraldReleaseClient.IsTizen40AssetName("HeraldReceiver-unsigned.tpk"), "primary api9");

        byte[] api9Bytes = Utf8NoBom.GetBytes("synthetic-api9-tpk");
        byte[] api4Bytes = Utf8NoBom.GetBytes("synthetic-api4-tpk");
        string api9Sha = Convert.ToHexString(SHA256.HashData(api9Bytes)).ToLowerInvariant();
        string api4Sha = Convert.ToHexString(SHA256.HashData(api4Bytes)).ToLowerInvariant();

        await using var server = new LoopbackHttpServer((ctx, baseUrl) =>
        {
            string path = ctx.Request.Url!.AbsolutePath;
            if (path == "/repos/iwinties/herald/releases")
            {
                string json = JsonSerializer.Serialize(new object[]
                {
                    new
                    {
                        tag_name = "v0.4.0-tizen",
                        name = "Herald Tizen 0.4.0",
                        draft = false,
                        prerelease = false,
                        published_at = "2026-12-18T00:00:00Z",
                        assets = new object[]
                        {
                            new { name = "HeraldReceiver-0.4.0-unsigned.tpk", size = api9Bytes.Length, browser_download_url = $"{baseUrl}/dl/HeraldReceiver-0.4.0-unsigned.tpk" },
                            new { name = "HeraldReceiver-0.4.0-unsigned.tpk.sha256", size = 100, browser_download_url = $"{baseUrl}/dl/HeraldReceiver-0.4.0-unsigned.tpk.sha256" },
                            new { name = "HeraldReceiver-0.4.0-tizen40-unsigned.tpk", size = api4Bytes.Length, browser_download_url = $"{baseUrl}/dl/HeraldReceiver-0.4.0-tizen40-unsigned.tpk" },
                            new { name = "HeraldReceiver-0.4.0-tizen40-unsigned.tpk.sha256", size = 100, browser_download_url = $"{baseUrl}/dl/HeraldReceiver-0.4.0-tizen40-unsigned.tpk.sha256" },
                        },
                    },
                    new
                    {
                        tag_name = "v0.3.0-api9-only",
                        name = "Herald Tizen 0.3.0",
                        draft = false,
                        prerelease = false,
                        published_at = "2026-12-15T00:00:00Z",
                        assets = new object[]
                        {
                            new { name = "HeraldReceiver-0.3.0-unsigned.tpk", size = api9Bytes.Length, browser_download_url = $"{baseUrl}/dl/HeraldReceiver-0.3.0-unsigned.tpk" },
                            new { name = "HeraldReceiver-0.3.0-unsigned.tpk.sha256", size = 100, browser_download_url = $"{baseUrl}/dl/HeraldReceiver-0.3.0-unsigned.tpk.sha256" },
                        },
                    },
                });
                return (200, "application/json", Utf8NoBom.GetBytes(json), null);
            }
            if (path.EndsWith("tizen40-unsigned.tpk", StringComparison.Ordinal))
                return (200, "application/octet-stream", api4Bytes, null);
            if (path.EndsWith("tizen40-unsigned.tpk.sha256", StringComparison.Ordinal))
                return (200, "text/plain", Utf8NoBom.GetBytes($"{api4Sha}  HeraldReceiver-0.4.0-tizen40-unsigned.tpk\n"), null);
            if (path.EndsWith("-unsigned.tpk", StringComparison.Ordinal))
                return (200, "application/octet-stream", api9Bytes, null);
            if (path.EndsWith("-unsigned.tpk.sha256", StringComparison.Ordinal))
                return (200, "text/plain", Utf8NoBom.GetBytes($"{api9Sha}  HeraldReceiver-0.4.0-unsigned.tpk\n"), null);
            return (404, "text/plain", Array.Empty<byte>(), null);
        });

        using var client = new HeraldReleaseClient(apiBaseUrl: server.BaseUrl, allowLoopbackHttp: true);

        HeraldTizenReleaseInfo r40 = await client.FetchLatestTizenReleaseAsync(targetTvPlatformVersion: "4.0").ConfigureAwait(false);
        AssertEqual("HeraldReceiver-0.4.0-tizen40-unsigned.tpk", r40.AssetName, "Tizen 4.0 selects tizen40 TPK");
        AssertEqual("HeraldReceiver-0.4.0-tizen40-unsigned.tpk.sha256", r40.Sha256AssetName, "Tizen 4.0 selects tizen40 sidecar");

        HeraldTizenReleaseInfo r65 = await client.FetchLatestTizenReleaseAsync(targetTvPlatformVersion: "6.5").ConfigureAwait(false);
        AssertEqual("HeraldReceiver-0.4.0-tizen40-unsigned.tpk", r65.AssetName, "Tizen 6.5 selects tizen40 TPK");

        HeraldTizenReleaseInfo r90 = await client.FetchLatestTizenReleaseAsync(targetTvPlatformVersion: "9.0").ConfigureAwait(false);
        AssertEqual("HeraldReceiver-0.4.0-unsigned.tpk", r90.AssetName, "Tizen 9.0 selects primary api9 TPK");
        AssertEqual("HeraldReceiver-0.4.0-unsigned.tpk.sha256", r90.Sha256AssetName, "Tizen 9.0 selects primary api9 sidecar");

        HeraldTizenReleaseInfo rNull = await client.FetchLatestTizenReleaseAsync(targetTvPlatformVersion: null).ConfigureAwait(false);
        AssertEqual("HeraldReceiver-0.4.0-unsigned.tpk", rNull.AssetName, "Unknown TV version defaults to primary api9 TPK");

        // Incomplete release (only api9 published) MUST fail closed for Tizen 4.0 instead of downloading the wrong edition.
        bool rejectedMissingEdition = false;
        try
        {
            await client.FetchLatestTizenReleaseAsync(tag: "v0.3.0-api9-only", targetTvPlatformVersion: "4.0").ConfigureAwait(false);
        }
        catch (InvalidOperationException ex)
        {
            rejectedMissingEdition = ex.Message.Contains("tizen40", StringComparison.OrdinalIgnoreCase);
        }
        AssertTrue(rejectedMissingEdition, "Missing tizen40 edition in tagged release must fail closed");

        // Explicitly malformed platform strings must fail closed instead of guessing api9.
        foreach (string badPlatform in new[] { "5.5 not supported", "tizen-5.5 invalid version", "Tizen 9.0" })
        {
            bool rejectedBadPlatform = false;
            try
            {
                await client.FetchLatestTizenReleaseAsync(targetTvPlatformVersion: badPlatform).ConfigureAwait(false);
            }
            catch (InvalidDataException)
            {
                rejectedBadPlatform = true;
            }
            AssertTrue(rejectedBadPlatform, $"Malformed platform '{badPlatform}' must fail closed before package selection");
        }
    }

    private static async Task TestReleaseClientSha256MismatchFailsClosedAsync()
    {
        using var temp = new TempDirectory();
        string downloadDir = Path.Combine(temp.Path, "downloads");
        Directory.CreateDirectory(downloadDir);
        byte[] tpkBytes = Utf8NoBom.GetBytes("fake-tpk-payload-bytes");
        string wrongSha256 = new('0', 64);

        await using var server = new LoopbackHttpServer((ctx, baseUrl) =>
        {
            string path = ctx.Request.Url!.AbsolutePath;
            if (path == "/dl/HeraldReceiver-0.3.0-unsigned.tpk")
                return (200, "application/octet-stream", tpkBytes, null);
            if (path == "/dl/HeraldReceiver-0.3.0-unsigned.tpk.sha256")
                return (200, "text/plain", Utf8NoBom.GetBytes($"{wrongSha256}  HeraldReceiver-0.3.0-unsigned.tpk\n"), null);
            return (404, "text/plain", Array.Empty<byte>(), null);
        });

        var release = new HeraldTizenReleaseInfo
        {
            TagName = "v0.3.0",
            ReleaseName = "0.3.0",
            AssetName = "HeraldReceiver-0.3.0-unsigned.tpk",
            TpkDownloadUrl = $"{server.BaseUrl}/dl/HeraldReceiver-0.3.0-unsigned.tpk",
            Sha256AssetName = "HeraldReceiver-0.3.0-unsigned.tpk.sha256",
            Sha256DownloadUrl = $"{server.BaseUrl}/dl/HeraldReceiver-0.3.0-unsigned.tpk.sha256",
        };

        string destPath = Path.Combine(downloadDir, "HeraldReceiver-0.3.0-unsigned.tpk");
        using var client = new HeraldReleaseClient(apiBaseUrl: server.BaseUrl, allowLoopbackHttp: true);

        await ExpectThrowsAsync<InvalidDataException>(
            () => client.DownloadVerifiedTpkAsync(release, destPath),
            "SHA-256 mismatch must throw InvalidDataException").ConfigureAwait(false);

        AssertEqual(false, File.Exists(destPath), "Destination file must not exist after mismatch");
        string[] leftovers = Directory.GetFiles(downloadDir);
        AssertEqual(0, leftovers.Length, "No temp/partial files may remain after mismatch");
    }

    private static async Task TestReleaseClientHostAndRedirectAllowlistAsync()
    {
        using var prodClient = new HeraldReleaseClient();
        prodClient.ValidateDownloadUri(new Uri("https://github.com/iwinties/herald/releases/download/v0.3.0/HeraldReceiver-0.3.0-unsigned.tpk"));
        prodClient.ValidateDownloadUri(new Uri("https://objects.githubusercontent.com/github-production-release-asset/12345"));
        prodClient.ValidateDownloadUri(new Uri("https://release-assets.githubusercontent.com/github-production-release-asset/12345"));

        ExpectThrows<InvalidOperationException>(
            () => prodClient.ValidateDownloadUri(new Uri("http://github.com/iwinties/herald/releases/download/v0.3.0/a.tpk")),
            "Non-HTTPS github.com must be rejected");
        ExpectThrows<InvalidOperationException>(
            () => prodClient.ValidateDownloadUri(new Uri("https://evil.example.com/HeraldReceiver-0.3.0-unsigned.tpk")),
            "Foreign HTTPS host must be rejected");
        ExpectThrows<InvalidOperationException>(
            () => prodClient.ValidateDownloadUri(new Uri("http://evil.example.com/HeraldReceiver-0.3.0-unsigned.tpk")),
            "Foreign HTTP host must be rejected");
        ExpectThrows<InvalidOperationException>(
            () => prodClient.ValidateDownloadUri(new Uri("http://127.0.0.1:8080/a.tpk")),
            "Loopback HTTP must be rejected when allowLoopbackHttp=false");

        using var temp = new TempDirectory();
        await using var server = new LoopbackHttpServer((ctx, _) =>
        {
            if (ctx.Request.Url!.AbsolutePath == "/dl/redirect-evil")
                return (302, "text/plain", Array.Empty<byte>(), "http://evil.example.com/HeraldReceiver-0.3.0-unsigned.tpk");
            return (404, "text/plain", Array.Empty<byte>(), null);
        });

        using var testClient = new HeraldReleaseClient(apiBaseUrl: server.BaseUrl, allowLoopbackHttp: true);
        var foreignRelease = new HeraldTizenReleaseInfo
        {
            TagName = "v0.3.0",
            ReleaseName = "0.3.0",
            AssetName = "HeraldReceiver-0.3.0-unsigned.tpk",
            TpkDownloadUrl = "http://evil.example.com/HeraldReceiver-0.3.0-unsigned.tpk",
        };
        await ExpectThrowsAsync<InvalidOperationException>(
            () => testClient.DownloadVerifiedTpkAsync(foreignRelease, Path.Combine(temp.Path, "x.tpk"), new string('a', 64)),
            "Foreign host must be rejected even in loopback test mode").ConfigureAwait(false);

        var redirectRelease = new HeraldTizenReleaseInfo
        {
            TagName = "v0.3.0",
            ReleaseName = "0.3.0",
            AssetName = "HeraldReceiver-0.3.0-unsigned.tpk",
            TpkDownloadUrl = $"{server.BaseUrl}/dl/redirect-evil",
        };
        await ExpectThrowsAsync<InvalidOperationException>(
            () => testClient.DownloadVerifiedTpkAsync(redirectRelease, Path.Combine(temp.Path, "y.tpk"), new string('a', 64)),
            "Redirect to foreign non-HTTPS host must be rejected").ConfigureAwait(false);
    }

    private const string HeraldManifestXml = """
<?xml version="1.0" encoding="UTF-8"?>
<manifest xmlns="http://tizen.org/ns/packages" package="co.tbrkr.herald" version="0.3.0" api-version="9.0">
  <profile name="tv"/>
  <ui-application appid="co.tbrkr.herald.tv" exec="Herald.Receiver.Tizen.dll" type="dotnet" multiple="false" taskmanage="true">
    <label>Herald</label>
    <icon>Herald.png</icon>
  </ui-application>
  <privileges>
    <privilege>http://tizen.org/privilege/window.priority.set</privilege>
    <privilege>http://tizen.org/privilege/internet</privilege>
    <privilege>http://tizen.org/privilege/appmanager.launch</privilege>
    <privilege>http://tizen.org/privilege/mediacontroller.client</privilege>
    <privilege>http://tizen.org/privilege/volume.set</privilege>
  </privileges>
</manifest>
""";

    private static void CreateSyntheticHeraldTpk(string outputPath)
    {
        CreateRawZip(outputPath, new[]
        {
            ("Herald.Receiver.Tizen.deps.json", Utf8NoBom.GetBytes("{\"libraries\":{\"Tizen.NET.API9/9.0.0.16760\":{}}}"), 0x81A40000u),
            ("bin/Herald.Receiver.Tizen.dll", Utf8NoBom.GetBytes("MZ-SYNTHETIC-HERALD-TIZEN-DLL-BYTES"), 0x81A40000u),
            ("res/fonts/mdi.ttf", new byte[] { 0x00, 0x01, 0x00, 0x00, 0x4D, 0x44, 0x49 }, 0x81A40000u),
            ("res/licenses/mdi_license.txt", Utf8NoBom.GetBytes("Apache-2.0"), 0x81A40000u),
            ("res/web/webrtc.html", Utf8NoBom.GetBytes("<!doctype html><html><body>webrtc</body></html>"), 0x81A40000u),
            ("shared/res/Herald.png", new byte[] { 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A }, 0x81A40000u),
            ("tizen-manifest.xml", Utf8NoBom.GetBytes(HeraldManifestXml), 0x81A40000u),
        });
    }

    private static void CreateSyntheticWgt(string outputPath)
    {
        const string configXml = """
<?xml version="1.0" encoding="UTF-8"?>
<widget xmlns="http://www.w3.org/ns/widgets" xmlns:tizen="http://tizen.org/ns/widgets" id="http://example.com/SamplePkg1" version="1.2.3" viewmodes="maximized">
  <tizen:application id="SamplePkg1.WebApp" package="SamplePkg1" required_version="6.5"/>
  <content src="index.html"/>
  <name>Sample TV Widget</name>
  <tizen:privilege name="http://tizen.org/privilege/internet"/>
  <tizen:privilege name="http://tizen.org/privilege/tv.inputdevice"/>
</widget>
""";
        CreateRawZip(outputPath, new[]
        {
            ("config.xml", Utf8NoBom.GetBytes(configXml), 0x81A40000u),
            ("index.html", Utf8NoBom.GetBytes("<!doctype html><html><body>widget</body></html>"), 0x81A40000u),
        });
    }

    private static void CreateRawZip(string path, IEnumerable<(string Name, byte[] Data, uint ExternalAttr)> entries)
    {
        using var fs = File.Create(path);
        using var zip = new ZipArchive(fs, ZipArchiveMode.Create, leaveOpen: false);
        foreach (var (name, data, extAttr) in entries)
        {
            ZipArchiveEntry entry = zip.CreateEntry(name, CompressionLevel.Optimal);
            entry.ExternalAttributes = unchecked((int)extAttr);
            using Stream s = entry.Open();
            s.Write(data, 0, data.Length);
        }
    }

    private static void CopyZipWithModification(
        string sourceZip,
        string destZip,
        Action<Dictionary<string, byte[]>> mutate)
    {
        var map = new Dictionary<string, byte[]>(StringComparer.Ordinal);
        using (var src = ZipFile.OpenRead(sourceZip))
        {
            foreach (ZipArchiveEntry entry in src.Entries)
            {
                using Stream s = entry.Open();
                using var ms = new MemoryStream();
                s.CopyTo(ms);
                map[entry.FullName] = ms.ToArray();
            }
        }

        mutate(map);

        CreateRawZip(
            destZip,
            map.OrderBy(kv => kv.Key, StringComparer.Ordinal)
               .Select(kv => (kv.Key, kv.Value, 0x81A40000u)));
    }

    private static string ReadZipEntryText(ZipArchive zip, string entryName)
    {
        ZipArchiveEntry entry = zip.GetEntry(entryName) ?? throw new Exception($"Missing zip entry {entryName}");
        using Stream s = entry.Open();
        using var reader = new StreamReader(s, Utf8NoBom);
        return reader.ReadToEnd();
    }

    private static byte[] CreateSelfSignedCaAndLeafP12(
        string leafCommonName,
        IReadOnlyList<string>? sanUris,
        string password)
    {
        DateTimeOffset now = DateTimeOffset.UtcNow;

        using RSA caRsa = RSA.Create(2048);
        var caReq = new CertificateRequest(
            $"CN={leafCommonName} Test CA",
            caRsa,
            HashAlgorithmName.SHA256,
            RSASignaturePadding.Pkcs1);
        caReq.CertificateExtensions.Add(new X509BasicConstraintsExtension(true, false, 0, true));
        caReq.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.KeyCertSign | X509KeyUsageFlags.CrlSign, true));
        caReq.CertificateExtensions.Add(new X509SubjectKeyIdentifierExtension(caReq.PublicKey, false));
        using X509Certificate2 caCert = caReq.CreateSelfSigned(now.AddDays(-1), now.AddYears(2));

        using RSA leafRsa = RSA.Create(2048);
        var leafReq = new CertificateRequest(
            $"CN={leafCommonName}",
            leafRsa,
            HashAlgorithmName.SHA256,
            RSASignaturePadding.Pkcs1);
        leafReq.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, true));
        leafReq.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature, true));
        leafReq.CertificateExtensions.Add(new X509SubjectKeyIdentifierExtension(leafReq.PublicKey, false));
        if (sanUris is { Count: > 0 })
            leafReq.CertificateExtensions.Add(BuildExactUriSanExtension(sanUris));

        byte[] serial = RandomNumberGenerator.GetBytes(16);
        serial[0] &= 0x7F;
        using X509Certificate2 leafSigned = leafReq.Create(caCert, now.AddDays(-1), now.AddYears(1), serial);
        using X509Certificate2 leafWithKey = leafSigned.CopyWithPrivateKey(leafRsa);
        using X509Certificate2 caPublicOnly = new(caCert.RawData);

        var collection = new X509Certificate2Collection { leafWithKey, caPublicOnly };
        return collection.Export(X509ContentType.Pkcs12, password)
            ?? throw new InvalidOperationException("Failed to export PKCS#12.");
    }

    private static byte[] CreateThreeTierLeafPlusIntermediateP12(
        string leafCommonName,
        IReadOnlyList<string>? sanUris,
        string password)
    {
        DateTimeOffset now = DateTimeOffset.UtcNow;

        using RSA rootRsa = RSA.Create(2048);
        var rootReq = new CertificateRequest("CN=Test VD Root CA", rootRsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        rootReq.CertificateExtensions.Add(new X509BasicConstraintsExtension(true, true, 1, true));
        rootReq.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.KeyCertSign | X509KeyUsageFlags.CrlSign, true));
        rootReq.CertificateExtensions.Add(new X509SubjectKeyIdentifierExtension(rootReq.PublicKey, false));
        using X509Certificate2 rootCert = rootReq.CreateSelfSigned(now.AddDays(-2), now.AddYears(5));

        using RSA intermRsa = RSA.Create(2048);
        var intermReq = new CertificateRequest($"CN={leafCommonName} VD Dev CA", intermRsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        intermReq.CertificateExtensions.Add(new X509BasicConstraintsExtension(true, true, 0, true));
        intermReq.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.KeyCertSign | X509KeyUsageFlags.CrlSign, true));
        intermReq.CertificateExtensions.Add(new X509SubjectKeyIdentifierExtension(intermReq.PublicKey, false));
        byte[] intermSerial = RandomNumberGenerator.GetBytes(16);
        intermSerial[0] &= 0x7F;
        using X509Certificate2 intermSigned = intermReq.Create(rootCert, now.AddDays(-1), now.AddYears(3), intermSerial);
        using X509Certificate2 intermWithKey = intermSigned.CopyWithPrivateKey(intermRsa);

        using RSA leafRsa = RSA.Create(2048);
        var leafReq = new CertificateRequest($"CN={leafCommonName}", leafRsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        leafReq.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, true));
        leafReq.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature, true));
        leafReq.CertificateExtensions.Add(new X509SubjectKeyIdentifierExtension(leafReq.PublicKey, false));
        if (sanUris is { Count: > 0 })
            leafReq.CertificateExtensions.Add(BuildExactUriSanExtension(sanUris));

        byte[] leafSerial = RandomNumberGenerator.GetBytes(16);
        leafSerial[0] &= 0x7F;
        using X509Certificate2 leafSigned = leafReq.Create(intermWithKey, now.AddDays(-1), now.AddYears(1), leafSerial);
        using X509Certificate2 leafWithKey = leafSigned.CopyWithPrivateKey(leafRsa);
        using X509Certificate2 intermPublicOnly = new(intermSigned.RawData);

        // Intentionally omit rootCert, matching Samsung author.p12 / distributor.p12 2-cert bundles.
        var collection = new X509Certificate2Collection { leafWithKey, intermPublicOnly };
        return collection.Export(X509ContentType.Pkcs12, password)
            ?? throw new InvalidOperationException("Failed to export intermediate PKCS#12.");
    }

    private static byte[] CreateForgedLeafWithMismatchedIntermediateP12(string leafCommonName, string password)
    {
        DateTimeOffset now = DateTimeOffset.UtcNow;

        using RSA rootRsa = RSA.Create(2048);
        var rootReq = new CertificateRequest("CN=Test VD Root CA", rootRsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        rootReq.CertificateExtensions.Add(new X509BasicConstraintsExtension(true, true, 1, true));
        rootReq.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.KeyCertSign, true));
        using X509Certificate2 rootCert = rootReq.CreateSelfSigned(now.AddDays(-2), now.AddYears(5));

        string intermSubject = $"CN={leafCommonName} VD Dev CA";
        using RSA realIntermRsa = RSA.Create(2048);
        var realIntermReq = new CertificateRequest(intermSubject, realIntermRsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        realIntermReq.CertificateExtensions.Add(new X509BasicConstraintsExtension(true, true, 0, true));
        realIntermReq.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.KeyCertSign, true));
        byte[] s1 = RandomNumberGenerator.GetBytes(16);
        s1[0] &= 0x7F;
        using X509Certificate2 realIntermCert = realIntermReq.Create(rootCert, now.AddDays(-1), now.AddYears(3), s1);

        // Rogue intermediate with identical subject DN but different key signs the leaf.
        using RSA rogueIntermRsa = RSA.Create(2048);
        var rogueIntermReq = new CertificateRequest(intermSubject, rogueIntermRsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        rogueIntermReq.CertificateExtensions.Add(new X509BasicConstraintsExtension(true, true, 0, true));
        rogueIntermReq.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.KeyCertSign, true));
        using X509Certificate2 rogueIntermCert = rogueIntermReq.CreateSelfSigned(now.AddDays(-1), now.AddYears(3));

        using RSA leafRsa = RSA.Create(2048);
        var leafReq = new CertificateRequest($"CN={leafCommonName}", leafRsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        leafReq.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, true));
        leafReq.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature, true));
        byte[] s2 = RandomNumberGenerator.GetBytes(16);
        s2[0] &= 0x7F;
        using X509Certificate2 leafSignedByRogue = leafReq.Create(rogueIntermCert, now.AddDays(-1), now.AddYears(1), s2);
        using X509Certificate2 leafWithKey = leafSignedByRogue.CopyWithPrivateKey(leafRsa);
        using X509Certificate2 realIntermPublic = new(realIntermCert.RawData);

        var collection = new X509Certificate2Collection { leafWithKey, realIntermPublic };
        return collection.Export(X509ContentType.Pkcs12, password)
            ?? throw new InvalidOperationException("Failed to export forged PKCS#12.");
    }

    private static byte[] CreateCertOnlyP12(string commonName, string password)
    {
        DateTimeOffset now = DateTimeOffset.UtcNow;
        using RSA rsa = RSA.Create(2048);
        var req = new CertificateRequest($"CN={commonName}", rsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        using X509Certificate2 fullCert = req.CreateSelfSigned(now.AddDays(-1), now.AddDays(30));
        using X509Certificate2 publicOnly = new(fullCert.RawData);
        var collection = new X509Certificate2Collection { publicOnly };
        return collection.Export(X509ContentType.Pkcs12, password)
            ?? throw new InvalidOperationException("Failed to export cert-only PKCS#12.");
    }

    private static void TestReviewRegressionsCanonicalizationKeyUsageAndExtraSig()
    {
        using var temp = new TempDirectory();
        string unsignedTpk = Path.Combine(temp.Path, "unsigned.tpk");
        string signedTpk = Path.Combine(temp.Path, "signed.tpk");
        CreateSyntheticHeraldTpk(unsignedTpk);

        const string pass = "p12pass";
        byte[] authorP12 = CreateThreeTierLeafPlusIntermediateP12("HeraldAuthor", sanUris: null, pass);
        byte[] distP12 = CreateThreeTierLeafPlusIntermediateP12(
            "TizenSDK",
            sanUris: new[] { "URN:tizen:packageid=", "URN:tizen:deviceid=TESTDUID01" },
            pass);

        TizenXmlDsigSigner.SignPackage(unsignedTpk, signedTpk, authorP12, pass, distP12, pass);
        TizenSignatureVerificationResult baseline = TizenSignatureVerifier.VerifyPackage(signedTpk, "TESTDUID01");
        AssertTrue(baseline.IsValid, "Baseline signed TPK must verify");
        AssertEqual(false, baseline.SamsungRootTrustVerified, "Offline verification must report SamsungRootTrustVerified=false");

        // 1. H7 Mutation 1: Rewrite <SignedInfo> to <ds:SignedInfo> with xmlns:ds on <Signature>
        string prefixedTpk = Path.Combine(temp.Path, "mut-prefix.tpk");
        MutateArchiveEntryText(signedTpk, prefixedTpk, "author-signature.xml", xml =>
            xml.Replace("<Signature Id=\"AuthorSignature\" xmlns=\"http://www.w3.org/2000/09/xmldsig#\">",
                        "<Signature Id=\"AuthorSignature\" xmlns=\"http://www.w3.org/2000/09/xmldsig#\" xmlns:ds=\"http://www.w3.org/2000/09/xmldsig#\">",
                        StringComparison.Ordinal)
               .Replace("<SignedInfo>", "<ds:SignedInfo>", StringComparison.Ordinal)
               .Replace("</SignedInfo>", "</ds:SignedInfo>", StringComparison.Ordinal));
        TizenSignatureVerificationResult resPrefix = TizenSignatureVerifier.VerifyPackage(prefixedTpk, "TESTDUID01");
        AssertTrue(!resPrefix.IsValid, "H7: prefixed <ds:SignedInfo> mutation MUST fail verification");

        // 2. H7 Mutation 2: Add inherited xml:lang="en" to <Signature> root -> changes C14N 1.1 #prop digest
        string langTpk = Path.Combine(temp.Path, "mut-xmllang.tpk");
        MutateArchiveEntryText(signedTpk, langTpk, "author-signature.xml", xml =>
            xml.Replace("<Signature Id=\"AuthorSignature\" xmlns=\"http://www.w3.org/2000/09/xmldsig#\">",
                        "<Signature Id=\"AuthorSignature\" xml:lang=\"en\" xmlns=\"http://www.w3.org/2000/09/xmldsig#\">",
                        StringComparison.Ordinal));
        TizenSignatureVerificationResult resLang = TizenSignatureVerifier.VerifyPackage(langTpk, "TESTDUID01");
        AssertTrue(!resLang.IsValid, "H7: inherited xml:lang on <Signature> MUST invalidate #prop digest");

        // 3. M1 Mutation 3: Add extra malformed signature2.xml
        string extraSigTpk = Path.Combine(temp.Path, "mut-sig2.tpk");
        File.Copy(signedTpk, extraSigTpk, overwrite: true);
        using (var fs = File.Open(extraSigTpk, FileMode.Open, FileAccess.ReadWrite))
        using (var zip = new ZipArchive(fs, ZipArchiveMode.Update))
        {
            var e = zip.CreateEntry("signature2.xml");
            using var s = e.Open();
            byte[] junk = Utf8NoBom.GetBytes("<malformed");
            s.Write(junk, 0, junk.Length);
        }
        TizenSignatureVerificationResult resSig2 = TizenSignatureVerifier.VerifyPackage(extraSigTpk, "TESTDUID01");
        AssertTrue(!resSig2.IsValid, "M1: extra signature2.xml MUST be rejected");

        // 4. M1 Mutation 4: Leaf cert restricted to KeyEncipherment (no DigitalSignature) MUST be rejected
        byte[] badKuAuthor = CreateLeafKeyUsageOnlyP12("BadKuAuthor", pass, X509KeyUsageFlags.KeyEncipherment);
        string badKuTpk = Path.Combine(temp.Path, "bad-ku.tpk");
        TizenXmlDsigSigner.SignPackage(unsignedTpk, badKuTpk, badKuAuthor, pass, distP12, pass);
        TizenSignatureVerificationResult resKu = TizenSignatureVerifier.VerifyPackage(badKuTpk, "TESTDUID01");
        AssertTrue(!resKu.IsValid, "M1: KeyEncipherment-only leaf MUST be rejected");
        AssertTrue(resKu.Errors.Any(e => e.Contains("DigitalSignature", StringComparison.Ordinal)),
            "M1: error should cite DigitalSignature KeyUsage");

        // 5. RSA-SHA512 + SHA-512 interoperability: both explicit C14N 1.0 #prop Transform (emitted by Tizen.NET.Sdk 1.2.1)
        //    and omitted #prop Transforms (W3C XMLDSIG C14N 1.0 default)
        string sha512ExplicitTpk = Path.Combine(temp.Path, "sdk-sha512-explicit.tpk");
        SignSyntheticSha512SdkStyle(unsignedTpk, sha512ExplicitTpk, authorP12, pass, distP12, pass, emitExplicitC14n10Transform: true);
        TizenSignatureVerificationResult res512Exp = TizenSignatureVerifier.VerifyPackage(sha512ExplicitTpk, "TESTDUID01");
        AssertTrue(res512Exp.IsValid && res512Exp.CoversExpectedDuid,
            $"SDK-style SHA-512 + explicit C14N 1.0 #prop Transform must verify cleanly: {string.Join("; ", res512Exp.Errors)}");
        AssertEqual(false, res512Exp.SamsungRootTrustVerified, "SHA-512 offline check still reports SamsungRootTrustVerified=false");

        string sha512OmittedTpk = Path.Combine(temp.Path, "sdk-sha512-omitted.tpk");
        SignSyntheticSha512SdkStyle(unsignedTpk, sha512OmittedTpk, authorP12, pass, distP12, pass, emitExplicitC14n10Transform: false);
        TizenSignatureVerificationResult res512Omit = TizenSignatureVerifier.VerifyPackage(sha512OmittedTpk, "TESTDUID01");
        AssertTrue(res512Omit.IsValid && res512Omit.CoversExpectedDuid,
            $"SHA-512 + omitted #prop Transforms (W3C default C14N 1.0) must verify cleanly: {string.Join("; ", res512Omit.Errors)}");

        // 6. Re-review High #2 & #3: CA-as-leaf rejected AND xml:base rejected in XMLDSIG verification
        byte[] caAsLeafAuthor = CreateLeafKeyUsageOnlyP12("CaAsLeafAuthor", pass, X509KeyUsageFlags.DigitalSignature | X509KeyUsageFlags.KeyCertSign, leafIsCa: true);
        string caLeafTpk = Path.Combine(temp.Path, "ca-as-leaf.tpk");
        TizenXmlDsigSigner.SignPackage(unsignedTpk, caLeafTpk, caAsLeafAuthor, pass, distP12, pass);
        TizenSignatureVerificationResult resCaLeaf = TizenSignatureVerifier.VerifyPackage(caLeafTpk, "TESTDUID01");
        AssertTrue(!resCaLeaf.IsValid, "CA certificate used as signing leaf MUST be rejected");
        AssertTrue(resCaLeaf.Errors.Any(e => e.Contains("BasicConstraints CA=true", StringComparison.Ordinal)),
            "CA-as-leaf rejection must cite BasicConstraints CA=true");

        string xmlBaseTpk = Path.Combine(temp.Path, "mut-xmlbase.tpk");
        MutateArchiveEntryText(signedTpk, xmlBaseTpk, "author-signature.xml", xml =>
            xml.Replace("<Signature Id=\"AuthorSignature\" xmlns=\"http://www.w3.org/2000/09/xmldsig#\">",
                        "<Signature Id=\"AuthorSignature\" xml:base=\"..\" xmlns=\"http://www.w3.org/2000/09/xmldsig#\">",
                        StringComparison.Ordinal));
        TizenSignatureVerificationResult resXmlBase = TizenSignatureVerifier.VerifyPackage(xmlBaseTpk, "TESTDUID01");
        AssertTrue(!resXmlBase.IsValid, "xml:base attribute in Tizen XMLDSIG MUST be rejected fail-closed");
        AssertTrue(resXmlBase.Errors.Any(e => e.Contains("xml:base", StringComparison.Ordinal)),
            "xml:base rejection must cite unsupported xml:base");

        // 7. Re-review High #3: W3C C14N 1.1 §2.4 relative & absolute xml:base resolution (including '..' + 'child/' -> '../child/')
        var xmlBaseCases = new (string Xml, string Expected)[]
        {
            ("<a xml:base=\"dir/\"><c/></a>", "<c xml:base=\"dir/\"></c>"),
            ("<a xml:base=\"sub/dir/file\"><c/></a>", "<c xml:base=\"sub/dir/file\"></c>"),
            ("<a xml:base=\"..\"><c xml:base=\"child/\"/></a>", "<c xml:base=\"../child/\"></c>"),
            ("<a xml:base=\"..\"><c xml:base=\"child\"/></a>", "<c xml:base=\"../child\"></c>"),
            ("<a xml:base=\"a/b/..\"><c xml:base=\"child/\"/></a>", "<c xml:base=\"a/child/\"></c>"),
            ("<a xml:base=\"a/.\"><c xml:base=\"child/\"/></a>", "<c xml:base=\"a/child/\"></c>"),
            ("<a xml:base=\"a/..\"><c xml:base=\"child/\"/></a>", "<c xml:base=\"child/\"></c>"),
            ("<a xml:base=\"\"><c xml:base=\"\"/></a>", "<c></c>"),
            ("<a xml:base=\"a/b/\"><c xml:base=\"../d/\"/></a>", "<c xml:base=\"a/d/\"></c>"),
            ("<a xml:base=\"a/b\"><c xml:base=\"d/e\"/></a>", "<c xml:base=\"a/d/e\"></c>"),
            ("<a xml:base=\"a/b/\"><b xml:base=\"../c/\"><c/></b></a>", "<c xml:base=\"a/c/\"></c>"),
            ("<a xml:base=\"../a/\"><b xml:base=\"../../b/\"><c/></b></a>", "<c xml:base=\"../../b/\"></c>"),
            ("<a xml:base=\"a/b/\"><c xml:base=\"..\"/></a>", "<c xml:base=\"a/\"></c>"),
            ("<a xml:base=\"a/\"><c xml:base=\"..\"/></a>", "<c xml:base=\".\"></c>"),
            ("<a xml:base=\"a/b/\"><c xml:base=\"../..\"/></a>", "<c xml:base=\".\"></c>"),
            ("<a xml:base=\"a/b/\"><c xml:base=\"../../..\"/></a>", "<c xml:base=\"..\"></c>"),
            ("<a xml:base=\"a/b/\"><c xml:base=\"../../../\"/></a>", "<c xml:base=\"../\"></c>"),
            ("<a xml:base=\"a/file\"><c xml:base=\"../../d\"/></a>", "<c xml:base=\"../d\"></c>"),
            ("<a xml:base=\"a/b/\"><c xml:base=\"\"/></a>", "<c xml:base=\"a/b/\"></c>"),
            ("<a xml:base=\"http://example.com/a/b/c\"><c xml:base=\"../d/\"/></a>", "<c xml:base=\"http://example.com/a/d/\"></c>"),
            ("<a xml:base=\"/a/b/\"><c xml:base=\"../c\"/></a>", "<c xml:base=\"/a/c\"></c>"),
        };
        foreach (var (xml, expected) in xmlBaseCases)
        {
            var xdoc = new System.Xml.XmlDocument { PreserveWhitespace = true };
            xdoc.LoadXml(xml);
            var targetC = (System.Xml.XmlElement)xdoc.GetElementsByTagName("c")[0]!;
            string actualDom = TizenCanonicalizer.CanonicalizeInclusive(targetC, c14n11: true);
            AssertEqual(expected, actualDom, $"DOM C14N 1.1 xml:base for {xml}");

            var linqDoc = System.Xml.Linq.XDocument.Parse(xml, System.Xml.Linq.LoadOptions.PreserveWhitespace);
            var targetX = linqDoc.Descendants("c").First();
            string actualX = TizenCanonicalizer.CanonicalizeInclusive(targetX);
            AssertEqual(expected, actualX, $"XElement C14N 1.1 xml:base for {xml}");
        }
    }

    private static void SignSyntheticSha512SdkStyle(
        string unsignedTpk,
        string outputTpk,
        byte[] authorP12,
        string authorPass,
        byte[] distP12,
        string distPass,
        bool emitExplicitC14n10Transform = true)
    {
        var entries = new List<(string Name, byte[] Bytes)>();
        using (var srcFs = File.OpenRead(unsignedTpk))
        using (var srcZip = new ZipArchive(srcFs, ZipArchiveMode.Read))
        {
            foreach (ZipArchiveEntry e in srcZip.Entries.OrderBy(x => x.FullName, StringComparer.Ordinal))
            {
                using var ms = new MemoryStream();
                using (var s = e.Open()) s.CopyTo(ms);
                entries.Add((e.FullName, ms.ToArray()));
            }
        }

        byte[] authorXml = BuildSdkStyleSha512Signature(entries, authorP12, authorPass, "AuthorSignature", TizenXmlDsigSigner.AuthorRoleUri, emitExplicitC14n10Transform);
        var distEntries = new List<(string Name, byte[] Bytes)>(entries) { ("author-signature.xml", authorXml) };
        byte[] distXml = BuildSdkStyleSha512Signature(distEntries, distP12, distPass, "DistributorSignature", TizenXmlDsigSigner.DistributorRoleUri, emitExplicitC14n10Transform);

        var outEntries = new List<(string Name, byte[] Bytes, uint Mode)>();
        foreach (var (name, bytes) in entries)
            outEntries.Add((name, bytes, 0x81A40000u));
        outEntries.Add(("author-signature.xml", authorXml, 0x81A40000u));
        outEntries.Add(("signature1.xml", distXml, 0x81A40000u));
        CreateRawZip(outputTpk, outEntries);
    }

    private static byte[] BuildSdkStyleSha512Signature(
        IReadOnlyList<(string Name, byte[] Bytes)> covered,
        byte[] p12Bytes,
        string password,
        string sigId,
        string roleUri,
        bool emitExplicitC14n10Transform)
    {
        var certs = new X509Certificate2Collection();
        certs.Import(p12Bytes, password, X509KeyStorageFlags.EphemeralKeySet);
        X509Certificate2 leaf = certs.Cast<X509Certificate2>().First(c => c.HasPrivateKey);
        using RSA rsa = leaf.GetRSAPrivateKey() ?? throw new InvalidOperationException("No RSA key");

        var doc = new System.Xml.XmlDocument { PreserveWhitespace = true };
        string objXml =
            $"<Signature Id=\"{sigId}\" xmlns=\"http://www.w3.org/2000/09/xmldsig#\">" +
            "<Object Id=\"prop\">" +
            $"<SignatureProperties xmlns:dsp=\"http://www.w3.org/2009/xmldsig-properties\">" +
            $"<SignatureProperty Id=\"profile\" Target=\"#{sigId}\"><dsp:Profile URI=\"http://www.w3.org/ns/widgets-digsig#profile\"></dsp:Profile></SignatureProperty>" +
            $"<SignatureProperty Id=\"role\" Target=\"#{sigId}\"><dsp:Role URI=\"{roleUri}\"></dsp:Role></SignatureProperty>" +
            $"<SignatureProperty Id=\"identifier\" Target=\"#{sigId}\"><dsp:Identifier></dsp:Identifier></SignatureProperty>" +
            "</SignatureProperties>" +
            "</Object>" +
            "</Signature>";
        doc.LoadXml(objXml);
        var objEl = (System.Xml.XmlElement)doc.DocumentElement!.FirstChild!;
        byte[] propC14n = TizenCanonicalizer.CanonicalizeInclusiveBytes(objEl, c14n11: false);
        string propDigest = Convert.ToBase64String(SHA512.HashData(propC14n));

        var refsSb = new StringBuilder();
        foreach (var (name, bytes) in covered)
        {
            string uri = string.Join("%2F", name.Split('/').Select(Uri.EscapeDataString));
            string digest = Convert.ToBase64String(SHA512.HashData(bytes));
            refsSb.Append($"<Reference URI=\"{uri}\"><DigestMethod Algorithm=\"http://www.w3.org/2001/04/xmlenc#sha512\"/><DigestValue>{digest}</DigestValue></Reference>");
        }
        string propTransforms = emitExplicitC14n10Transform
            ? "<Transforms><Transform Algorithm=\"http://www.w3.org/TR/2001/REC-xml-c14n-20010315\"/></Transforms>"
            : string.Empty;
        refsSb.Append($"<Reference URI=\"#prop\">{propTransforms}<DigestMethod Algorithm=\"http://www.w3.org/2001/04/xmlenc#sha512\"/><DigestValue>{propDigest}</DigestValue></Reference>");

        string signedInfoXml =
            "<SignedInfo>" +
            "<CanonicalizationMethod Algorithm=\"http://www.w3.org/2001/10/xml-exc-c14n#\"/>" +
            "<SignatureMethod Algorithm=\"http://www.w3.org/2001/04/xmldsig-more#rsa-sha512\"/>" +
            refsSb +
            "</SignedInfo>";

        var certsSb = new StringBuilder();
        certsSb.Append($"<X509Certificate>{Convert.ToBase64String(leaf.RawData)}</X509Certificate>");
        foreach (X509Certificate2 c in certs)
        {
            if (!c.RawData.SequenceEqual(leaf.RawData))
                certsSb.Append($"<X509Certificate>{Convert.ToBase64String(c.RawData)}</X509Certificate>");
        }

        string draftXml =
            $"<Signature Id=\"{sigId}\" xmlns=\"http://www.w3.org/2000/09/xmldsig#\">" +
            signedInfoXml +
            "<SignatureValue>PLACEHOLDER</SignatureValue>" +
            $"<KeyInfo><X509Data>{certsSb}</X509Data></KeyInfo>" +
            objEl.OuterXml +
            "</Signature>";

        var finalDoc = new System.Xml.XmlDocument { PreserveWhitespace = true };
        finalDoc.LoadXml(draftXml);
        var siEl = (System.Xml.XmlElement)finalDoc.DocumentElement!.ChildNodes[0]!;
        byte[] siC14n = TizenCanonicalizer.CanonicalizeExclusiveBytes(siEl);
        byte[] sigBytes = rsa.SignData(siC14n, HashAlgorithmName.SHA512, RSASignaturePadding.Pkcs1);
        finalDoc.DocumentElement.ChildNodes[1]!.InnerText = Convert.ToBase64String(sigBytes);
        return Utf8NoBom.GetBytes(finalDoc.OuterXml);
    }

    private static void MutateArchiveEntryText(string srcZip, string dstZip, string entryName, Func<string, string> mutator)
    {
        File.Copy(srcZip, dstZip, overwrite: true);
        using var fs = File.Open(dstZip, FileMode.Open, FileAccess.ReadWrite);
        using var zip = new ZipArchive(fs, ZipArchiveMode.Update);
        var existing = zip.GetEntry(entryName) ?? throw new InvalidOperationException($"Missing {entryName}");
        string text;
        using (var sr = new StreamReader(existing.Open(), Encoding.UTF8))
            text = sr.ReadToEnd();
        string mutated = mutator(text);
        AssertTrue(!string.Equals(text, mutated, StringComparison.Ordinal), $"Mutator did not change {entryName}");
        existing.Delete();
        var replacement = zip.CreateEntry(entryName);
        using var sw = replacement.Open();
        byte[] bytes = Utf8NoBom.GetBytes(mutated);
        sw.Write(bytes, 0, bytes.Length);
    }

    private static byte[] CreateLeafKeyUsageOnlyP12(
        string leafCommonName,
        string password,
        X509KeyUsageFlags leafKeyUsage,
        bool leafIsCa = false)
    {
        DateTimeOffset now = DateTimeOffset.UtcNow;
        using RSA caRsa = RSA.Create(2048);
        var caReq = new CertificateRequest($"CN={leafCommonName} CA", caRsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        caReq.CertificateExtensions.Add(new X509BasicConstraintsExtension(true, true, 0, true));
        caReq.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.KeyCertSign, true));
        using X509Certificate2 caCert = caReq.CreateSelfSigned(now.AddDays(-2), now.AddYears(2));

        using RSA leafRsa = RSA.Create(2048);
        var leafReq = new CertificateRequest($"CN={leafCommonName}", leafRsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        leafReq.CertificateExtensions.Add(new X509BasicConstraintsExtension(leafIsCa, false, 0, true));
        leafReq.CertificateExtensions.Add(new X509KeyUsageExtension(leafKeyUsage, true));
        byte[] serial = RandomNumberGenerator.GetBytes(16);
        serial[0] &= 0x7F;
        using X509Certificate2 leafSigned = leafReq.Create(caCert, now.AddDays(-1), now.AddYears(1), serial);
        using X509Certificate2 leafWithKey = leafSigned.CopyWithPrivateKey(leafRsa);
        using X509Certificate2 caPublicOnly = new(caCert.RawData);
        var collection = new X509Certificate2Collection { leafWithKey, caPublicOnly };
        return collection.Export(X509ContentType.Pkcs12, password)
            ?? throw new InvalidOperationException("Failed to export bad-KU PKCS#12.");
    }

    private static X509Extension BuildExactUriSanExtension(IReadOnlyList<string> uris)
    {
        var writer = new AsnWriter(AsnEncodingRules.DER);
        var uriTag = new Asn1Tag(TagClass.ContextSpecific, 6, isConstructed: false);
        using (writer.PushSequence())
        {
            foreach (string uri in uris)
                writer.WriteCharacterString(UniversalTagNumber.IA5String, uri, uriTag);
        }

        return new X509Extension("2.5.29.17", writer.Encode(), critical: false);
    }

    private static void AssertTrue(bool condition, string message)
    {
        if (!condition)
            throw new Exception("Assertion failed: " + message);
    }

    private static void AssertEqual<T>(T expected, T actual, string label)
    {
        if (!EqualityComparer<T>.Default.Equals(expected, actual))
            throw new Exception($"Assertion failed ({label}): expected '{expected}', got '{actual}'.");
    }

    private static void ExpectThrows<TException>(Action action, string label)
        where TException : Exception
    {
        try
        {
            action();
        }
        catch (TException)
        {
            return;
        }
        catch (Exception ex)
        {
            throw new Exception($"Expected {typeof(TException).Name} for '{label}', got {ex.GetType().Name}: {ex.Message}");
        }

        throw new Exception($"Expected {typeof(TException).Name} for '{label}', but no exception was thrown.");
    }

    private static async Task ExpectThrowsAsync<TException>(Func<Task> action, string label)
        where TException : Exception
    {
        try
        {
            await action().ConfigureAwait(false);
        }
        catch (TException)
        {
            return;
        }
        catch (Exception ex)
        {
            throw new Exception($"Expected {typeof(TException).Name} for '{label}', got {ex.GetType().Name}: {ex.Message}");
        }

        throw new Exception($"Expected {typeof(TException).Name} for '{label}', but no exception was thrown.");
    }

    private sealed class TempDirectory : IDisposable
    {
        public string Path { get; }

        public TempDirectory()
        {
            Path = System.IO.Path.Combine(
                System.IO.Path.GetTempPath(),
                "herald-signing-tests-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(Path);
        }

        public void Dispose()
        {
            try
            {
                if (Directory.Exists(Path))
                    Directory.Delete(Path, recursive: true);
            }
            catch
            {
                // Best-effort cleanup.
            }
        }
    }

    private sealed class LoopbackHttpServer : IAsyncDisposable
    {
        private readonly HttpListener _listener;
        private readonly CancellationTokenSource _cts = new();
        private readonly Task _loopTask;

        public string BaseUrl { get; }

        public LoopbackHttpServer(
            Func<HttpListenerContext, string, (int Status, string ContentType, byte[] Body, string? RedirectLocation)> handler)
        {
            int port = GetFreeLoopbackPort();
            BaseUrl = $"http://127.0.0.1:{port}";
            _listener = new HttpListener();
            _listener.Prefixes.Add(BaseUrl + "/");
            _listener.Start();

            _loopTask = Task.Run(async () =>
            {
                while (!_cts.IsCancellationRequested)
                {
                    HttpListenerContext ctx;
                    try
                    {
                        ctx = await _listener.GetContextAsync().ConfigureAwait(false);
                    }
                    catch
                    {
                        break;
                    }

                    try
                    {
                        var (status, contentType, body, redirect) = handler(ctx, BaseUrl);
                        ctx.Response.StatusCode = status;
                        ctx.Response.ContentType = contentType;
                        if (!string.IsNullOrEmpty(redirect))
                            ctx.Response.Headers["Location"] = redirect;
                        ctx.Response.ContentLength64 = body.Length;
                        if (body.Length > 0)
                            await ctx.Response.OutputStream.WriteAsync(body, _cts.Token).ConfigureAwait(false);
                    }
                    catch
                    {
                        try { ctx.Response.StatusCode = 500; } catch { }
                    }
                    finally
                    {
                        try { ctx.Response.Close(); } catch { }
                    }
                }
            });
        }

        public async ValueTask DisposeAsync()
        {
            _cts.Cancel();
            try { _listener.Stop(); } catch { }
            try { _listener.Close(); } catch { }
            try { await _loopTask.ConfigureAwait(false); } catch { }
            _cts.Dispose();
        }

        private static int GetFreeLoopbackPort()
        {
            using var tcp = new TcpListener(IPAddress.Loopback, 0);
            tcp.Start();
            int port = ((IPEndPoint)tcp.LocalEndpoint).Port;
            tcp.Stop();
            return port;
        }
    }
}
