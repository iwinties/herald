using System.Buffers.Binary;
using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;

namespace Herald.TizenInstaller.Sdb.Tests;

/// <summary>
/// Comprehensive offline test suite covering SDB wire framing, <see cref="SdbClient"/>,
/// <see cref="SdbErrorCatalog"/>, <see cref="TvDiscovery"/>, and <see cref="TvReadinessEvaluator"/>.
/// </summary>
public static class SdbAndDiscoveryTests
{
    public sealed record TestSuiteResult(int Passed, int Failed, IReadOnlyList<string> Failures);

    public static async Task<TestSuiteResult> RunAllAsync()
    {
        var tests = new (string Name, Func<Task> Action)[]
        {
            ("SdbProtocol_HeaderMagicAdditiveChecksumAndValidation", TestProtocolHeaderAndValidationAsync),
            ("SdbClient_CnxnHandshakeAndMaxDataNegotiation", TestCnxnHandshakeAndNegotiationAsync),
            ("SdbClient_ImmediateDisconnectActionableError", TestImmediateDisconnectErrorAsync),
            ("SdbClient_CapabilitiesAndDuidFallback", TestCapabilitiesAndDuidFallbackAsync),
            ("SdbClient_PushFile200KiBByteIdenticalAndMaxDataSplit", TestPushFile200KiBAsync),
            ("SdbClient_PushFileFailAndBounds", TestPushFileFailAndBoundsAsync),
            ("SdbClient_ListAppsAllFormats", TestListAppsFormatsAsync),
            ("SdbClient_InstallSuccessAndPkgcmdFallback", TestInstallSuccessAndPkgcmdFallbackAsync),
            ("SdbErrorCatalog_AllFourCodesLiveAndDirect", TestErrorCatalogAllFourCodesAsync),
            ("SdbClient_UninstallLaunchAndCleanTemp", TestUninstallLaunchAndCleanTempAsync),
            ("SdbClient_RejectsShellMetacharactersAndInvalidExt", TestRejectShellMetacharactersAsync),
            ("TvDiscovery_LocalLanSsdpAndMdnsHelpers", TestDiscoveryHelpersAsync),
            ("TvDiscovery_ProbeHostAllReadinessStatesAndTlsPin", TestProbeHostAllReadinessStatesAsync),
            ("SdbClient_ReferenceCapabilityColonFallbackAndErrorPrecedence", TestReferenceCapabilityAndErrorPrecedenceAsync),
            ("SdbAuthKey_EncodingPrehashedSha1SignAndLazyStore", TestSdbAuthKeyAndStoreAsync),
            ("SdbClient_RsaAuthHandshakeEnrollmentAndFailClosed", TestSdbClientRsaAuthAsync),
            ("SdbClient_TransientConnectRetryAndGetDuidRetry", TestTransientConnectAndGetDuidRetriesAsync),
            ("TvReadiness_RtlReversedIpAndCertificateClockHint", TestRtlReversedIpAndClockHintAsync),
            ("SdbClient_LaunchNumericErrorsAppId2PidAndDetailedProbeOutcomes", TestLaunchNumericErrorsAndDetailedProbeAsync)
        };

        int passed = 0;
        int failed = 0;
        var failures = new List<string>();

        foreach ((string name, Func<Task> action) in tests)
        {
            try
            {
                await action().ConfigureAwait(false);
                Console.WriteLine($"  PASS {name}");
                passed++;
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine($"  FAIL {name}: {ex.Message}");
                failures.Add($"{name}: {ex}");
                failed++;
            }
        }

        return new TestSuiteResult(passed, failed, failures);
    }

    private static async Task TestProtocolHeaderAndValidationAsync()
    {
        // Verify exact little-endian command constants.
        Check((uint)SdbCommand.CNXN == 0x4e584e43u, "CNXN constant mismatch");
        Check((uint)SdbCommand.OPEN == 0x4e45504fu, "OPEN constant mismatch");
        Check((uint)SdbCommand.OKAY == 0x59414b4fu, "OKAY constant mismatch");
        Check((uint)SdbCommand.WRTE == 0x45545257u, "WRTE constant mismatch");
        Check((uint)SdbCommand.CLSE == 0x45534c43u, "CLSE constant mismatch");
        Check((uint)SdbCommand.SYNC == 0x434e5953u, "SYNC constant mismatch");
        Check((uint)SdbCommand.AUTH == 0x48545541u, "AUTH constant mismatch");

        byte[] payload = Encoding.UTF8.GetBytes("host::\0");
        uint expectedSum = 0;
        foreach (byte b in payload)
        {
            expectedSum = unchecked(expectedSum + b);
        }

        Check(SdbProtocol.ComputeDataCheck(payload) == expectedSum, "Additive byte-sum mismatch");

        var msg = new SdbMessage(SdbCommand.CNXN, SdbProtocol.ProtocolVersion, SdbProtocol.MaxData, payload);
        byte[] frame = SdbProtocol.Serialize(msg);
        Check(frame.Length == 24 + payload.Length, "Frame length must be 24 + payload");
        Check(BinaryPrimitives.ReadUInt32LittleEndian(frame.AsSpan(0, 4)) == 0x4e584e43u, "Header cmd bytes mismatch");
        Check(BinaryPrimitives.ReadUInt32LittleEndian(frame.AsSpan(4, 4)) == 0x01000000u, "Header arg0 mismatch");
        Check(BinaryPrimitives.ReadUInt32LittleEndian(frame.AsSpan(8, 4)) == 65536u, "Header arg1 mismatch");
        Check(BinaryPrimitives.ReadUInt32LittleEndian(frame.AsSpan(12, 4)) == (uint)payload.Length, "Header len mismatch");
        Check(BinaryPrimitives.ReadUInt32LittleEndian(frame.AsSpan(16, 4)) == expectedSum, "Header data_check mismatch");
        Check(BinaryPrimitives.ReadUInt32LittleEndian(frame.AsSpan(20, 4)) == (0x4e584e43u ^ 0xFFFFFFFFu), "Header magic mismatch");

        // Round-trip over stream.
        using (var ms = new MemoryStream())
        {
            await SdbProtocol.WriteMessageAsync(ms, msg).ConfigureAwait(false);
            ms.Position = 0;
            SdbMessage? readBack = await SdbProtocol.ReadMessageAsync(ms).ConfigureAwait(false);
            Check(readBack is not null, "ReadMessageAsync returned null");
            Check(readBack!.Command == SdbCommand.CNXN, "Command round-trip failed");
            Check(readBack.Arg0 == SdbProtocol.ProtocolVersion, "Arg0 round-trip failed");
            Check(readBack.Arg1 == SdbProtocol.MaxData, "Arg1 round-trip failed");
            Check(readBack.Payload.SequenceEqual(payload), "Payload round-trip failed");
        }

        // Bad magic -> InvalidDataException
        byte[] badMagic = (byte[])frame.Clone();
        badMagic[20] ^= 0x01;
        ExpectThrows<InvalidDataException>(() => SdbProtocol.Deserialize(badMagic), "Bad magic must throw InvalidDataException");

        // Oversized DataLength (> 1_048_576) -> InvalidDataException
        byte[] oversized = new byte[24];
        BinaryPrimitives.WriteUInt32LittleEndian(oversized.AsSpan(0, 4), (uint)SdbCommand.WRTE);
        BinaryPrimitives.WriteUInt32LittleEndian(oversized.AsSpan(12, 4), 1_048_577u);
        BinaryPrimitives.WriteUInt32LittleEndian(oversized.AsSpan(20, 4), SdbProtocol.ComputeMagic(SdbCommand.WRTE));
        ExpectThrows<InvalidDataException>(() => SdbProtocol.Deserialize(oversized), "Oversized DataLength must throw InvalidDataException");

        // Bad DataCheck (corrupted payload byte) -> InvalidDataException
        byte[] badCheck = (byte[])frame.Clone();
        badCheck[24] ^= 0x04;
        ExpectThrows<InvalidDataException>(() => SdbProtocol.Deserialize(badCheck), "Bad DataCheck must throw InvalidDataException");
        using (var badStream = new MemoryStream(badCheck))
        {
            await ExpectThrowsAsync<InvalidDataException>(
                () => SdbProtocol.ReadMessageAsync(badStream),
                "ReadMessageAsync must reject corrupted checksum").ConfigureAwait(false);
        }
    }

    private static async Task TestCnxnHandshakeAndNegotiationAsync()
    {
        // High remote MaxData (262144) capped to 65536
        await using (var server = new MockSdbdServer { ServerMaxData = 262144 })
        await using (var client = new SdbClient("127.0.0.1", server.Port))
        {
            await client.ConnectAsync().ConfigureAwait(false);
            Check(client.IsConnected, "Client should be connected");
            Check(client.NegotiatedMaxData == 65536, $"Expected MaxData 65536, got {client.NegotiatedMaxData}");
            Check(client.RemoteBanner?.Contains("SamsungTV", StringComparison.Ordinal) == true, "Banner missing");
        }

        // Mid remote MaxData (16384) honored
        await using (var server = new MockSdbdServer { ServerMaxData = 16384 })
        await using (var client = new SdbClient("127.0.0.1", server.Port))
        {
            await client.ConnectAsync().ConfigureAwait(false);
            Check(client.NegotiatedMaxData == 16384, $"Expected MaxData 16384, got {client.NegotiatedMaxData}");
        }

        // Low remote MaxData (1024) floored to 4096
        await using (var server = new MockSdbdServer { ServerMaxData = 1024 })
        await using (var client = new SdbClient("127.0.0.1", server.Port))
        {
            await client.ConnectAsync().ConfigureAwait(false);
            Check(client.NegotiatedMaxData == 4096, $"Expected MaxData floor 4096, got {client.NegotiatedMaxData}");
        }
    }

    private static async Task TestImmediateDisconnectErrorAsync()
    {
        await using var server = new MockSdbdServer { DropOnConnect = true };
        await using var client = new SdbClient("127.0.0.1", server.Port, controlTimeout: TimeSpan.FromSeconds(3));
        var ex = await ExpectThrowsAsync<SdbException>(
            () => client.ConnectAsync(),
            "Immediate drop on CNXN must throw SdbException").ConfigureAwait(false);
        Check(
            ex.Message.Contains("Developer Mode", StringComparison.OrdinalIgnoreCase) &&
            ex.Message.Contains("Host PC IP", StringComparison.OrdinalIgnoreCase),
            $"Error message should guide user on Developer Mode / Host PC IP, got: {ex.Message}");
    }

    private static async Task TestCapabilitiesAndDuidFallbackAsync()
    {
        // Case 1: duid present in capability
        await using (var server = new MockSdbdServer { FragmentServerWrites = true })
        await using (var client = new SdbClient("127.0.0.1", server.Port))
        {
            await client.ConnectAsync().ConfigureAwait(false);
            SdbCapabilities caps = await client.GetCapabilitiesAsync().ConfigureAwait(false);
            Check(caps.Duid == "TESTDUID0001", $"Expected DUID TESTDUID0001, got {caps.Duid}");
            Check(caps.PlatformVersion == "9.0", $"Expected platform_version 9.0, got {caps.PlatformVersion}");
            Check(caps.ModelName == "QN65TEST", $"Expected model_name QN65TEST, got {caps.ModelName}");
            Check(caps.CpuArch == "armv7", $"Expected cpu_arch armv7, got {caps.CpuArch}");
            Check(caps.SdkToolPath == "/home/owner/share/tmp/sdk_tools", $"Unexpected sdk_toolpath: {caps.SdkToolPath}");
            Check(caps.SdbdVersion == "2.2.31", $"Unexpected sdbd_version: {caps.SdbdVersion}");
            Check(caps.ProfileName == "tv", $"Unexpected profile_name: {caps.ProfileName}");

            string duid = await client.GetDuidAsync().ConfigureAwait(false);
            Check(duid == "TESTDUID0001", $"GetDuidAsync returned {duid}");
            Check(!server.ExecutedDestinations.Contains("shell:0 getduid"), "Should not invoke getduid when capability provides duid");
        }

        // Case 2: duid missing from capability -> fallback to shell:0 getduid
        await using (var server = new MockSdbdServer { FallbackDuid = "  FALLBACKDUID777  " })
        {
            server.Capabilities.Remove("duid");
            await using var client = new SdbClient("127.0.0.1", server.Port);
            await client.ConnectAsync().ConfigureAwait(false);
            string duid = await client.GetDuidAsync().ConfigureAwait(false);
            Check(duid == "FALLBACKDUID777", $"Expected trimmed fallback DUID, got '{duid}'");
            Check(server.ExecutedDestinations.Contains("shell:0 getduid"), "Expected fallback to shell:0 getduid");
        }
    }

    private static async Task TestPushFile200KiBAsync()
    {
        byte[] expectedBytes = new byte[204_800]; // 200 KiB
        var rng = new Random(20261217);
        rng.NextBytes(expectedBytes);

        string tempFile = Path.Combine(Path.GetTempPath(), $"herald-sdb-test-{Guid.NewGuid():N}.tpk");
        await File.WriteAllBytesAsync(tempFile, expectedBytes).ConfigureAwait(false);
        try
        {
            // Push with MaxData = 65536 (DATA packet 8 + 65536 = 65544 splits across WRTE frames!)
            await using (var server = new MockSdbdServer { ServerMaxData = 65536 })
            await using (var client = new SdbClient("127.0.0.1", server.Port))
            {
                await client.ConnectAsync().ConfigureAwait(false);
                long lastSent = -1;
                long lastTotal = -1;
                int callbacks = 0;

                const string remotePath = "/home/owner/share/tmp/sdk_tools/tmp/HeraldTest.tpk";
                await client.PushFileAsync(
                    tempFile,
                    remotePath,
                    unixMode: 0x1A4,
                    onProgress: (sent, total) =>
                    {
                        lastSent = sent;
                        lastTotal = total;
                        callbacks++;
                    }).ConfigureAwait(false);

                Check(callbacks >= 4, $"Expected at least 4 progress callbacks for 200 KiB, got {callbacks}");
                Check(lastSent == expectedBytes.Length && lastTotal == expectedBytes.Length, "Final progress mismatch");
                Check(server.PushedFiles.TryGetValue(remotePath, out byte[]? received), "Server did not receive file");
                Check(received!.SequenceEqual(expectedBytes), "200 KiB pushed file bytes differ from source");
                Check(server.PushedFileModes[remotePath] == 0x1A4, "Unix mode mismatch");
                Check(server.MaxObservedWrteBytes <= 65536, $"WRTE frame exceeded MaxData: {server.MaxObservedWrteBytes}");
            }

            // Push with constrained remote MaxData = 8192 -> verifies WRTE frames stay <= 8192!
            await using (var server = new MockSdbdServer { ServerMaxData = 8192 })
            await using (var client = new SdbClient("127.0.0.1", server.Port))
            {
                await client.ConnectAsync().ConfigureAwait(false);
                const string remotePath = "/tmp/herald-8k.tpk";
                await client.PushFileAsync(tempFile, remotePath).ConfigureAwait(false);
                Check(server.PushedFiles[remotePath].SequenceEqual(expectedBytes), "8K-framed 200 KiB bytes differ");
                Check(server.MaxObservedWrteBytes <= 8192, $"WRTE frame exceeded negotiated 8192: {server.MaxObservedWrteBytes}");
            }
        }
        finally
        {
            try { File.Delete(tempFile); } catch { }
        }
    }

    private static async Task TestPushFileFailAndBoundsAsync()
    {
        string tempFile = Path.Combine(Path.GetTempPath(), $"herald-sdb-fail-{Guid.NewGuid():N}.tpk");
        string hugeFile = Path.Combine(Path.GetTempPath(), $"herald-sdb-huge-{Guid.NewGuid():N}.tpk");
        await File.WriteAllBytesAsync(tempFile, Encoding.UTF8.GetBytes("test-payload")).ConfigureAwait(false);
        // Create sparse 128 MiB + 1 byte file (consumes zero disk blocks on ext4/tmpfs).
        await using (var fs = new FileStream(hugeFile, FileMode.Create, FileAccess.Write, FileShare.None))
        {
            fs.SetLength(SdbClient.MaxPushFileBytes + 1);
        }

        try
        {
            await using var server = new MockSdbdServer { SyncFailMessage = "No space left on device" };
            await using var client = new SdbClient("127.0.0.1", server.Port);
            await client.ConnectAsync().ConfigureAwait(false);

            var failEx = await ExpectThrowsAsync<SdbException>(
                () => client.PushFileAsync(tempFile, "/tmp/test.tpk"),
                "sync:FAIL must throw SdbException").ConfigureAwait(false);
            Check(failEx.Message.Contains("No space left on device", StringComparison.Ordinal), "FAIL reason missing");

            await ExpectThrowsAsync<FileNotFoundException>(
                () => client.PushFileAsync(tempFile + ".missing", "/tmp/test.tpk"),
                "Missing file must throw FileNotFoundException").ConfigureAwait(false);

            await ExpectThrowsAsync<ArgumentOutOfRangeException>(
                () => client.PushFileAsync(hugeFile, "/tmp/huge.tpk"),
                ">128 MiB file must throw ArgumentOutOfRangeException").ConfigureAwait(false);
        }
        finally
        {
            try { File.Delete(tempFile); } catch { }
            try { File.Delete(hugeFile); } catch { }
        }
    }

    private static async Task TestListAppsFormatsAsync()
    {
        // Unit check all three formats
        string mixed =
            "app_title = 'Herald'   app_tizen_id = 'co.tbrkr.herald.tv'   pkg_id = 'co.tbrkr.herald'\n" +
            "'YouTube' '1112990019.YouTube'\n" +
            "pkg_type [tpk]\tpkgid [com.example.demo]\tname [Demo App]\tversion [1.0.0]\n";

        IReadOnlyList<SdbInstalledApp> parsed = SdbClient.ParseAppList(mixed);
        Check(parsed.Count == 3, $"Expected 3 parsed apps, got {parsed.Count}");
        Check(parsed[0] == new SdbInstalledApp("Herald", "co.tbrkr.herald.tv", "co.tbrkr.herald"), "Entry 0 mismatch");
        Check(parsed[1] == new SdbInstalledApp("YouTube", "1112990019.YouTube", "1112990019"), "Entry 1 mismatch");
        Check(parsed[2] == new SdbInstalledApp("Demo App", "com.example.demo", "com.example.demo"), "Entry 2 mismatch");

        // Live call against MockSdbdServer
        await using var server = new MockSdbdServer();
        await using var client = new SdbClient("127.0.0.1", server.Port);
        await client.ConnectAsync().ConfigureAwait(false);
        IReadOnlyList<SdbInstalledApp> live = await client.ListAppsAsync().ConfigureAwait(false);
        Check(live.Count == 2, $"Expected 2 live apps, got {live.Count}");
        Check(live[0].PkgId == "co.tbrkr.herald" && live[0].AppId == "co.tbrkr.herald.tv", "Live Herald entry mismatch");
        Check(live[1].PkgId == "org1234567" && live[1].Name == "Sample App", "Live Sample entry mismatch");
    }

    private static async Task TestInstallSuccessAndPkgcmdFallbackAsync()
    {
        // 1. Direct vd_appinstall success + streaming callback
        await using (var server = new MockSdbdServer
        {
            InstallOutput = "installing...\nwas_install_app return WAS_TRUE\ninstall completed\n",
            FragmentServerWrites = true
        })
        await using (var client = new SdbClient("127.0.0.1", server.Port))
        {
            await client.ConnectAsync().ConfigureAwait(false);
            var lines = new List<string>();
            SdbInstallResult res = await client.InstallPackageAsync(
                "co.tbrkr.herald",
                "/tmp/Herald.tpk",
                "tpk",
                onOutput: line => lines.Add(line)).ConfigureAwait(false);

            Check(res.Success, "Expected vd_appinstall success");
            Check(res.ErrorCategory == SdbErrorCatalog.CategoryNone, "Expected CategoryNone");
            Check(lines.Count == 3, $"Expected 3 streamed lines, got {lines.Count}");
            Check(
                server.ExecutedDestinations.Contains("shell:0 vd_appinstall co.tbrkr.herald /tmp/Herald.tpk"),
                "Expected shell:0 vd_appinstall invocation");
            Check(
                !server.ExecutedDestinations.Any(d => d.Contains("pkgcmd", StringComparison.Ordinal)),
                "Should not fall back to pkgcmd on success");
        }

        // 2. Fallback to pkgcmd when vd_appinstall reports unknown command
        await using (var server = new MockSdbdServer
        {
            RejectVdAppInstall = true,
            InstallOutput = "__return_cb req_id[1] pkg_type[tpk] key[end] val[ok]\n"
        })
        await using (var client = new SdbClient("127.0.0.1", server.Port))
        {
            await client.ConnectAsync().ConfigureAwait(false);
            SdbInstallResult res = await client.InstallPackageAsync(
                "co.tbrkr.herald",
                "/tmp/Herald.tpk",
                "tpk").ConfigureAwait(false);

            Check(res.Success, "Expected pkgcmd fallback success");
            Check(
                server.ExecutedDestinations.Contains("shell:/usr/bin/pkgcmd -i -t tpk -p \"/tmp/Herald.tpk\" -q"),
                "Expected fallback to /usr/bin/pkgcmd -i -t tpk");
        }

        // 3. Fallback to pkgcmd when vd_appinstall stream OPEN is refused with CLSE (with .wgt extension)
        await using (var server = new MockSdbdServer
        {
            RejectVdAppInstallWithClse = true,
            InstallOutput = "install completed\n"
        })
        await using (var client = new SdbClient("127.0.0.1", server.Port))
        {
            await client.ConnectAsync().ConfigureAwait(false);
            SdbInstallResult res = await client.InstallPackageAsync(
                "com.example.web",
                "/tmp/Sample.wgt",
                "wgt").ConfigureAwait(false);

            Check(res.Success, "Expected CLSE-triggered pkgcmd fallback success");
            Check(
                server.ExecutedDestinations.Contains("shell:/usr/bin/pkgcmd -i -t wgt -p \"/tmp/Sample.wgt\" -q"),
                "Expected fallback to /usr/bin/pkgcmd -i -t wgt");
        }
    }

    private static async Task TestErrorCatalogAllFourCodesAsync()
    {
        var cases = new (string Output, string ExpectedCode, string ExpectedCategory)[]
        {
            ("processing result : Check certificate error : [118, -12] failed", "[118, -12]", SdbErrorCatalog.CategoryCertificateOrAccountMismatch),
            ("error code: 118012", "[118, -12]", SdbErrorCatalog.CategoryCertificateOrAccountMismatch),
            ("processing result : [118, -19] failed", "[118, -19]", SdbErrorCatalog.CategoryUnsupportedTizenVersion),
            ("install failed: 118019", "[118, -19]", SdbErrorCatalog.CategoryUnsupportedTizenVersion),
            ("processing result : [118, -22] failed", "[118, -22]", SdbErrorCatalog.CategoryAuthorCertificateMismatch),
            ("Author certificate not match", "[118, -22]", SdbErrorCatalog.CategoryAuthorCertificateMismatch),
            ("processing result : [118, -11] failed", "[118, -11]", SdbErrorCatalog.CategoryInvalidSignature)
        };

        foreach ((string output, string expectedCode, string expectedCategory) in cases)
        {
            SdbInstallResult direct = SdbErrorCatalog.ParseInstallOutput(output);
            Check(!direct.Success, $"Output '{output}' must fail");
            Check(direct.ErrorCode == expectedCode, $"Expected code {expectedCode}, got {direct.ErrorCode}");
            Check(direct.ErrorCategory == expectedCategory, $"Expected category {expectedCategory}, got {direct.ErrorCategory}");
            Check(!string.IsNullOrWhiteSpace(direct.UserGuidance), "Guidance must be non-empty");
        }

        // Verify live InstallPackageAsync returns structured failure WITHOUT falling back to pkgcmd.
        await using var server = new MockSdbdServer
        {
            InstallOutput = "processing result : Check certificate error : [118, -12] failed\n"
        };
        await using var client = new SdbClient("127.0.0.1", server.Port);
        await client.ConnectAsync().ConfigureAwait(false);

        SdbInstallResult live = await client.InstallPackageAsync("co.tbrkr.herald", "/tmp/Herald.tpk", "tpk")
            .ConfigureAwait(false);
        Check(!live.Success, "Live [118, -12] must not succeed");
        Check(live.ErrorCategory == SdbErrorCatalog.CategoryCertificateOrAccountMismatch, "Live category mismatch");
        Check(
            !server.ExecutedDestinations.Any(d => d.Contains("pkgcmd", StringComparison.Ordinal)),
            "Genuine [118, -12] error must not trigger pkgcmd fallback");
    }

    private static async Task TestUninstallLaunchAndCleanTempAsync()
    {
        // Direct vd_appuninstall, execute PID parsing, and rmfile
        await using (var server = new MockSdbdServer
        {
            UninstallOutput = "was_uninstall_app return WAS_TRUE\n",
            LaunchOutput = "app_id[co.tbrkr.herald.tv] pid[9876] successfully launched\n"
        })
        await using (var client = new SdbClient("127.0.0.1", server.Port))
        {
            await client.ConnectAsync().ConfigureAwait(false);

            SdbInstallResult un = await client.UninstallPackageAsync("co.tbrkr.herald").ConfigureAwait(false);
            Check(un.Success, "vd_appuninstall should succeed");
            Check(server.ExecutedDestinations.Contains("shell:0 vd_appuninstall co.tbrkr.herald"), "Missing vd_appuninstall call");

            int? pid = await client.LaunchAppAsync("co.tbrkr.herald.tv").ConfigureAwait(false);
            Check(pid == 9876, $"Expected PID 9876, got {pid}");
            Check(server.ExecutedDestinations.Contains("shell:0 execute co.tbrkr.herald.tv"), "Missing execute call");

            await client.CleanTempAsync("/tmp/Herald.tpk").ConfigureAwait(false);
            Check(server.RemovedFiles.Contains("/tmp/Herald.tpk"), "rmfile should record removed path");
            Check(!server.ExecutedDestinations.Any(d => d.Contains("/bin/rm", StringComparison.Ordinal)), "Should not fall back when rmfile succeeds");
        }

        // Fallbacks: pkgcmd -u and /bin/rm -f, plus launch without PID
        await using (var server = new MockSdbdServer
        {
            RejectVdAppUninstall = true,
            RejectRmFile = true,
            UninstallOutput = "val[ok]\n",
            LaunchOutput = "successfully launched\n"
        })
        await using (var client = new SdbClient("127.0.0.1", server.Port))
        {
            await client.ConnectAsync().ConfigureAwait(false);

            SdbInstallResult un = await client.UninstallPackageAsync("co.tbrkr.herald").ConfigureAwait(false);
            Check(un.Success, "pkgcmd -u fallback should succeed");
            Check(server.ExecutedDestinations.Contains("shell:/usr/bin/pkgcmd -u -n co.tbrkr.herald -q"), "Missing pkgcmd -u fallback");

            int? pid = await client.LaunchAppAsync("co.tbrkr.herald.tv").ConfigureAwait(false);
            Check(pid is null, "Launch without PID should return null");

            await client.CleanTempAsync("/tmp/Herald.tpk").ConfigureAwait(false);
            Check(server.ExecutedDestinations.Contains("shell:/bin/rm -f \"/tmp/Herald.tpk\""), "Missing /bin/rm -f fallback");
            Check(server.RemovedFiles.Contains("/tmp/Herald.tpk"), "Fallback rm should record removed path");
        }
    }

    private static async Task TestRejectShellMetacharactersAsync()
    {
        await using var server = new MockSdbdServer();
        await using var client = new SdbClient("127.0.0.1", server.Port);
        await client.ConnectAsync().ConfigureAwait(false);

        string[] badIds =
        {
            "",
            "   ",
            "co.tbrkr.herald;id",
            "co.tbrkr.herald|cat",
            "co.tbrkr.herald$(whoami)",
            "co.tbrkr.herald`id`",
            "co.tbrkr.herald name",
            "../evil",
            "a..b",
            "-rf"
        };

        foreach (string badId in badIds)
        {
            await ExpectThrowsAsync<ArgumentException>(
                () => client.InstallPackageAsync(badId, "/tmp/a.tpk", "tpk"),
                $"Install must reject packageId '{badId}'").ConfigureAwait(false);
            await ExpectThrowsAsync<ArgumentException>(
                () => client.UninstallPackageAsync(badId),
                $"Uninstall must reject packageId '{badId}'").ConfigureAwait(false);
            await ExpectThrowsAsync<ArgumentException>(
                () => client.LaunchAppAsync(badId),
                $"Launch must reject appId '{badId}'").ConfigureAwait(false);
        }

        string[] badPaths =
        {
            "",
            "/tmp/../etc/passwd",
            "/tmp/a;rm -rf /",
            "/tmp/$(id).tpk",
            "/tmp/`id`.tpk",
            "/tmp/a\"b.tpk",
            "/tmp/a'b.tpk",
            "/tmp/a|b.tpk",
            "/tmp/a&b.tpk",
            "/tmp/a b.tpk",
            "/tmp/a\nb.tpk",
            "-rf"
        };

        foreach (string badPath in badPaths)
        {
            await ExpectThrowsAsync<ArgumentException>(
                () => client.InstallPackageAsync("co.tbrkr.herald", badPath, "tpk"),
                $"Install must reject remotePath '{badPath}'").ConfigureAwait(false);
            await ExpectThrowsAsync<ArgumentException>(
                () => client.CleanTempAsync(badPath),
                $"CleanTemp must reject remotePath '{badPath}'").ConfigureAwait(false);
        }

        string[] badExts = { "", ".tpk", "TPK", "sh", "tpk;id", "apk" };
        foreach (string badExt in badExts)
        {
            await ExpectThrowsAsync<ArgumentException>(
                () => client.InstallPackageAsync("co.tbrkr.herald", "/tmp/a.tpk", badExt),
                $"Install must reject packageExt '{badExt}'").ConfigureAwait(false);
        }

        Check(server.ExecutedDestinations.IsEmpty, "Rejected inputs must never open any SDB stream");
    }

    private static Task TestDiscoveryHelpersAsync()
    {
        IReadOnlyList<string> localIps = TvDiscovery.GetLocalLanAddresses();
        foreach (string ip in localIps)
        {
            Check(IPAddress.TryParse(ip, out IPAddress? parsed), $"Invalid local IP returned: {ip}");
            Check(parsed!.AddressFamily == AddressFamily.InterNetwork, $"Expected IPv4 only: {ip}");
            Check(!IPAddress.IsLoopback(parsed), $"Loopback must be excluded: {ip}");
            byte[] b = parsed.GetAddressBytes();
            Check(!(b[0] == 169 && b[1] == 254), $"Link-local 169.254.x.x must be excluded: {ip}");
        }

        // Private LAN filter checks
        Check(TvDiscovery.IsPrivateLanIpv4(new IPAddress(new byte[] { 192, 168, 1, 50 })), "192.168/16 must be private LAN");
        Check(TvDiscovery.IsPrivateLanIpv4(IPAddress.Parse("10.0.0.12")), "10.x must be private LAN");
        Check(TvDiscovery.IsPrivateLanIpv4(IPAddress.Parse("172.16.4.2")), "172.16.x must be private LAN");
        Check(!TvDiscovery.IsPrivateLanIpv4(IPAddress.Parse("172.32.0.1")), "172.32.x is public");
        Check(!TvDiscovery.IsPrivateLanIpv4(IPAddress.Parse("169.254.1.2")), "APIPA is not private LAN");
        Check(!TvDiscovery.IsPrivateLanIpv4(IPAddress.Parse("127.0.0.1")), "Loopback is not private LAN");
        Check(!TvDiscovery.IsPrivateLanIpv4(IPAddress.Parse("8.8.8.8")), "Public IP is not private LAN");

        // SSDP probe & LOCATION parsing
        byte[] ssdp = TvDiscovery.BuildSsdpSearchPacket(TvDiscovery.SsdpTargetSamsungRcr, mxSeconds: 2);
        string ssdpText = Encoding.ASCII.GetString(ssdp);
        Check(ssdpText.Contains("M-SEARCH * HTTP/1.1", StringComparison.Ordinal), "SSDP method line missing");
        Check(ssdpText.Contains("HOST: 239.255.255.250:1900", StringComparison.Ordinal), "SSDP HOST missing");
        Check(ssdpText.Contains("ST: urn:samsung.com:device:RemoteControlReceiver:1", StringComparison.Ordinal), "SSDP ST missing");

        string fakeSsdpReply =
            "HTTP/1.1 200 OK\r\n" +
            "LOCATION: http://10.0.10.42:9197/dmr\r\n" +
            "ST: urn:dial-multiscreen-org:service:dial:1\r\n\r\n";
        Check(TvDiscovery.TryParseSsdpLocationHost(fakeSsdpReply, out IPAddress? locIp), "LOCATION parse failed");
        Check(locIp!.Equals(IPAddress.Parse("10.0.10.42")), "Unexpected parsed LOCATION IP");

        // mDNS PTR query builder & response A-record parser
        byte[] query = TvDiscovery.BuildMdnsPtrQuery(TvDiscovery.MdnsHeraldServiceType);
        Check(query.Length > 16, "mDNS query too short");
        Check(query[5] == 1, "mDNS QDCOUNT must be 1");
        Check(query[query.Length - 4] == 0x00 && query[query.Length - 3] == 0x0C, "mDNS QTYPE must be PTR (12)");
        Check(query[query.Length - 2] == 0x80 && query[query.Length - 1] == 0x01, "mDNS QCLASS must be IN|QU (0x8001)");

        // Construct synthetic mDNS response with an A record for herald-test.local -> 10.0.10.55
        byte[] mdnsResp = BuildSyntheticMdnsAResponse("herald-test.local", IPAddress.Parse("10.0.10.55"));
        IReadOnlyList<IPAddress> parsedIps = TvDiscovery.ParseMdnsResponseIpv4Addresses(mdnsResp);
        Check(parsedIps.Count == 1 && parsedIps[0].Equals(IPAddress.Parse("10.0.10.55")), "mDNS A-record parse failed");

        // Cyclic DNS compression pointer loop must terminate safely without hanging or throwing
        byte[] cyclicMdns =
        {
            0x00, 0x00, 0x84, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00,
            0xC0, 0x0C, // pointer to offset 12 (self-loop!)
            0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x78, 0x00, 0x04, 192, 168, 1, 9
        };
        Check(TvDiscovery.ParseMdnsResponseIpv4Addresses(cyclicMdns).Count == 0, "Cyclic DNS pointer must be rejected");

        // Version comparison checks
        Check(TvReadinessEvaluator.ComparePlatformVersions("9.0", "9.0") == 0, "9.0 == 9.0");
        Check(TvReadinessEvaluator.ComparePlatformVersions("10.0", "9.0") > 0, "10.0 > 9.0");
        Check(TvReadinessEvaluator.ComparePlatformVersions("8.5", "9.0") < 0, "8.5 < 9.0");
        Check(TvReadinessEvaluator.ComparePlatformVersions("6.5", "9.0") < 0, "6.5 < 9.0");

        // Virtual container/VPN interface filtering (must exclude Docker/VPN bridges without hiding physical/VLAN NICs)
        foreach (string excluded in new[] { "docker0", "br-033eb21c5d35", "veth9a1bc2", "hassio", "tailscale0", "wg0", "virbr0", "cni0", "utun3" })
        {
            Check(TvDiscovery.IsExcludedInterfaceName(excluded), $"Expected '{excluded}' to be excluded");
        }
        foreach (string included in new[] { "enp2s0", "eth0", "eth0.30", "iot30", "wlan0", "en0", "br0", "br-lan", "bond0" })
        {
            Check(!TvDiscovery.IsExcludedInterfaceName(included), $"Expected '{included}' to be included");
        }

        // Route-matched and subnet-matched preferred Host PC IP resolution on multi-VLAN hosts
        string[] multiVlanIps = { "10.0.50.10", "10.0.60.20", "10.20.1.2" };
        Check(
            TvDiscovery.ResolvePreferredLocalIp(
                "10.0.60.55",
                multiVlanIps,
                routeLookup: _ => IPAddress.Parse("10.0.60.20")) == "10.0.60.20",
            "Route lookup match must beat list order");
        Check(
            TvDiscovery.ResolvePreferredLocalIp(
                "10.0.60.55",
                multiVlanIps,
                routeLookup: _ => null) == "10.0.60.20",
            "Same-/24 fallback must pick matching VLAN IP");
        Check(
            TvDiscovery.ResolvePreferredLocalIp(
                "10.20.5.9",
                multiVlanIps,
                routeLookup: _ => null) == "10.20.1.2",
            "Same-/16 fallback must pick matching RFC1918 subnet IP");
        Check(
            TvDiscovery.ResolvePreferredLocalIp(
                "127.0.0.1",
                new[] { "10.0.50.10" },
                routeLookup: _ => IPAddress.Parse("127.0.0.1")) == "10.0.50.10",
            "Single-IP list must preserve caller IP for loopback tests");

        // Multi-VLAN readiness evaluation must recommend preferredHostIp and flag another local NIC as WrongHostIp when SDB fails
        var devOffRest = new TvRestInfo("TestTV", "QN65TEST", "Tizen", "0", "0.0.0.0", null, "on", "uuid:1");
        TvReadinessReport devOffReport = TvReadinessEvaluator.Evaluate(
            devOffRest,
            sdbCapabilities: null,
            heraldInfo: null,
            localIps: multiVlanIps,
            requiredApiVersion: "9.0",
            preferredHostIp: "10.0.60.20");
        Check(devOffReport.State == TvReadinessState.DeveloperModeOff, "Expected DeveloperModeOff");
        Check(devOffReport.DetectedHostIp == "10.0.60.20", $"Expected preferred host IP 10.0.60.20, got {devOffReport.DetectedHostIp}");
        Check(devOffReport.Instructions.Any(s => s.Contains("10.0.60.20", StringComparison.Ordinal)), "Instructions must suggest route-matched VLAN IP");

        var wrongNicRest = new TvRestInfo("TestTV", "QN65TEST", "Tizen", "1", "10.0.50.10", null, "on", "uuid:1");
        TvReadinessReport wrongNicReport = TvReadinessEvaluator.Evaluate(
            wrongNicRest,
            sdbCapabilities: null,
            heraldInfo: null,
            localIps: multiVlanIps,
            requiredApiVersion: "9.0",
            preferredHostIp: "10.0.60.20");
        Check(wrongNicReport.State == TvReadinessState.WrongHostIp, $"Expected WrongHostIp when TV points to non-routed NIC, got {wrongNicReport.State}");
        Check(wrongNicReport.DetectedHostIp == "10.0.60.20", "WrongHostIp must report preferred VLAN IP");

        var rightNicRest = new TvRestInfo("TestTV", "QN65TEST", "Tizen", "1", "10.0.60.20", null, "on", "uuid:1");
        TvReadinessReport rightNicReport = TvReadinessEvaluator.Evaluate(
            rightNicRest,
            sdbCapabilities: null,
            heraldInfo: null,
            localIps: multiVlanIps,
            requiredApiVersion: "9.0",
            preferredHostIp: "10.0.60.20");
        Check(rightNicReport.State == TvReadinessState.NeedsRebootOrBlocked, $"Expected NeedsRebootOrBlocked when TV points to preferred VLAN IP, got {rightNicReport.State}");
        Check(rightNicReport.DetectedHostIp == "10.0.60.20", "NeedsRebootOrBlocked must report preferred VLAN IP");

        // Real sdbd capability payloads begin with a 2-byte binary length header (e.g. 0x7F 0x02) before the first key
        SdbCapabilities framedCaps = SdbCapabilities.Parse("\u007F\u0002secure_protocol:enabled\nplatform_version:4.0\n");
        Check(framedCaps.Raw.TryGetValue("secure_protocol", out string? sp) && sp == "enabled", "Binary length prefix must be stripped from first capability key");
        Check(framedCaps.PlatformVersion == "4.0", "PlatformVersion after framed header mismatch");

        return Task.CompletedTask;
    }

    private static async Task TestProbeHostAllReadinessStatesAsync()
    {
        IReadOnlyList<string> mockHostIps = new[] { "10.0.50.10" };
        int closedPort = GetUnusedLoopbackPort();

        // 1. Ready + verified Herald HTTPS :7979/v1/info leaf cert SHA-256
        await using (var sdb = new MockSdbdServer())
        await using (var rest = new MockTvRestServer(BuildRestJson(devMode: "1", devIp: "10.0.50.10")))
        await using (var herald = new MockHeraldHttpsServer(tamperCertSha: false, appName: "herald"))
        {
            DiscoveredTv tv = await TvDiscovery.ProbeHostAsync(
                "127.0.0.1",
                restPort: rest.Port,
                heraldPort: herald.Port,
                sdbPort: sdb.Port,
                probeSdb: false,
                localLanAddresses: mockHostIps,
                requiredApiVersion: "9.0").ConfigureAwait(false);

            Check(tv.RestInfo is not null && tv.RestInfo.ModelName == "QN65TEST", "RestInfo parse mismatch");
            Check(tv.RestInfo!.DeveloperMode == "1" && tv.RestInfo.DeveloperIp == "10.0.50.10", "DeveloperMode/IP mismatch");
            Check(tv.SdbCapabilities is not null && tv.SdbCapabilities.Duid == "TESTDUID0001", "SDB auto-probe should succeed");
            Check(tv.HeraldInfo is not null, "Herald HTTPS probe should succeed");
            Check(tv.HeraldInfo!.App == "herald" && tv.HeraldInfo.CertSha256 == herald.CertSha256, "Herald cert_sha256 mismatch");
            Check(tv.HeraldInfo.Version == "0.5.0" && tv.HeraldInfo.Edition == "tizen", "Herald version/edition mismatch");
            Check(tv.Readiness.State == TvReadinessState.Ready, $"Expected Ready, got {tv.Readiness.State}");
        }

        // 2. Herald TLS fingerprint mismatch & non-herald app must fail closed
        await using (var heraldBadSha = new MockHeraldHttpsServer(tamperCertSha: true, appName: "herald"))
        await using (var heraldBadApp = new MockHeraldHttpsServer(tamperCertSha: false, appName: "not-herald"))
        {
            DiscoveredTv tvBadSha = await TvDiscovery.ProbeHostAsync(
                "127.0.0.1",
                restPort: closedPort,
                heraldPort: heraldBadSha.Port,
                sdbPort: closedPort,
                probeSdb: false,
                localLanAddresses: mockHostIps,
                requiredApiVersion: null).ConfigureAwait(false);
            Check(tvBadSha.HeraldInfo is null, "Mismatched cert_sha256 must fail closed (HeraldInfo == null)");

            DiscoveredTv tvBadApp = await TvDiscovery.ProbeHostAsync(
                "127.0.0.1",
                restPort: closedPort,
                heraldPort: heraldBadApp.Port,
                sdbPort: closedPort,
                probeSdb: false,
                localLanAddresses: mockHostIps,
                requiredApiVersion: null).ConfigureAwait(false);
            Check(tvBadApp.HeraldInfo is null, "Non-herald app must fail closed (HeraldInfo == null)");
        }

        // 3. Oversized :8001/api/v2/ response (> 64 KiB) rejected safely
        await using (var hugeRest = new MockTvRestServer(new string('A', TvDiscovery.MaxRestResponseBytes + 1024)))
        {
            DiscoveredTv tvHuge = await TvDiscovery.ProbeHostAsync(
                "127.0.0.1",
                restPort: hugeRest.Port,
                heraldPort: closedPort,
                sdbPort: closedPort,
                probeSdb: false,
                localLanAddresses: mockHostIps,
                requiredApiVersion: null).ConfigureAwait(false);
            Check(tvHuge.RestInfo is null, "Oversized >64 KiB REST response must be rejected");
        }

        // 4. DeveloperModeOff
        await using (var restOff = new MockTvRestServer(BuildRestJson(devMode: "0", devIp: "")))
        {
            DiscoveredTv tv = await TvDiscovery.ProbeHostAsync(
                "127.0.0.1",
                restPort: restOff.Port,
                heraldPort: closedPort,
                sdbPort: closedPort,
                probeSdb: false,
                localLanAddresses: mockHostIps,
                requiredApiVersion: "9.0").ConfigureAwait(false);

            Check(tv.Readiness.State == TvReadinessState.DeveloperModeOff, $"Expected DeveloperModeOff, got {tv.Readiness.State}");
            Check(tv.Readiness.Instructions.Any(s => s.Contains("10.0.50.10", StringComparison.Ordinal)), "Instructions must include detected host LAN IP");
            Check(tv.Readiness.Instructions.Any(s => s.Contains("1, 2, 3, 4, 5", StringComparison.Ordinal)), "Instructions must include 12345 sequence");
        }

        // 5. WrongHostIp
        await using (var restWrongIp = new MockTvRestServer(BuildRestJson(devMode: "1", devIp: "10.99.99.99")))
        {
            DiscoveredTv tv = await TvDiscovery.ProbeHostAsync(
                "127.0.0.1",
                restPort: restWrongIp.Port,
                heraldPort: closedPort,
                sdbPort: closedPort,
                probeSdb: false,
                localLanAddresses: mockHostIps,
                requiredApiVersion: "9.0").ConfigureAwait(false);

            Check(tv.Readiness.State == TvReadinessState.WrongHostIp, $"Expected WrongHostIp, got {tv.Readiness.State}");
            Check(tv.Readiness.TvDeveloperIp == "10.99.99.99", "TvDeveloperIp mismatch");
            Check(tv.Readiness.Instructions.Any(s => s.Contains("10.0.50.10", StringComparison.Ordinal)), "WrongHostIp instructions must include local LAN IP");
        }

        // 6. NeedsRebootOrBlocked (Developer Mode ON + matching IP, but SDB drops/closed)
        await using (var sdbDrop = new MockSdbdServer { DropOnConnect = true })
        await using (var restMatch = new MockTvRestServer(BuildRestJson(devMode: "1", devIp: "10.0.50.10")))
        {
            DiscoveredTv tv = await TvDiscovery.ProbeHostAsync(
                "127.0.0.1",
                restPort: restMatch.Port,
                heraldPort: closedPort,
                sdbPort: sdbDrop.Port,
                probeSdb: false,
                localLanAddresses: mockHostIps,
                requiredApiVersion: "9.0").ConfigureAwait(false);

            Check(tv.Readiness.State == TvReadinessState.NeedsRebootOrBlocked, $"Expected NeedsRebootOrBlocked, got {tv.Readiness.State}");
            Check(!string.IsNullOrWhiteSpace(tv.SdbError), "Expected SdbError detail when SDB probe fails");
            Check(tv.Readiness.Instructions.Any(s => s.Contains("26101", StringComparison.Ordinal)), "Instructions should mention TCP 26101");
        }

        // 7. UnsupportedTizenVersion (TV reports platform_version 7.0, package requires 9.0)
        await using (var sdbOld = new MockSdbdServer())
        await using (var restMatch = new MockTvRestServer(BuildRestJson(devMode: "1", devIp: "10.0.50.10")))
        {
            sdbOld.Capabilities["platform_version"] = "7.0";
            DiscoveredTv tv = await TvDiscovery.ProbeHostAsync(
                "127.0.0.1",
                restPort: restMatch.Port,
                heraldPort: closedPort,
                sdbPort: sdbOld.Port,
                probeSdb: false,
                localLanAddresses: mockHostIps,
                requiredApiVersion: "9.0").ConfigureAwait(false);

            Check(tv.Readiness.State == TvReadinessState.UnsupportedTizenVersion, $"Expected UnsupportedTizenVersion, got {tv.Readiness.State}");
            Check(tv.Readiness.TvPlatformVersion == "7.0" && tv.Readiness.RequiredApiVersion == "9.0", "Version fields mismatch");
        }

        // 8. Unreachable (default 6-arg ProbeHostAsync signature check too)
        {
            DiscoveredTv tv = await TvDiscovery.ProbeHostAsync(
                "127.0.0.1",
                restPort: closedPort,
                heraldPort: closedPort,
                sdbPort: closedPort,
                probeSdb: true).ConfigureAwait(false);

            Check(tv.Readiness.State == TvReadinessState.Unreachable, $"Expected Unreachable, got {tv.Readiness.State}");
            Check(tv.RestInfo is null && tv.HeraldInfo is null && tv.SdbCapabilities is null, "All probe info should be null");
        }

        // 9. Reject malformed / injection host strings
        await ExpectThrowsAsync<ArgumentException>(
            () => TvDiscovery.ProbeHostAsync("127.0.0.1/evil"),
            "Host with path must be rejected").ConfigureAwait(false);
        await ExpectThrowsAsync<ArgumentException>(
            () => TvDiscovery.ProbeHostAsync("user@127.0.0.1"),
            "Host with userinfo must be rejected").ConfigureAwait(false);
    }

    private static string BuildRestJson(string devMode, string devIp)
    {
        return "{" +
               "\"device\":{" +
               "\"name\":\"[TV] Test Room\"," +
               "\"modelName\":\"QN65TEST\"," +
               "\"OS\":\"Tizen\"," +
               $"\"developerMode\":\"{devMode}\"," +
               $"\"developerIP\":\"{devIp}\"," +
               "\"wifiMac\":\"AA:BB:CC:DD:EE:FF\"," +
               "\"PowerState\":\"on\"," +
               "\"id\":\"uuid:00000000-0000-0000-0000-000000000001\"" +
               "}}";
    }

    private static byte[] BuildSyntheticMdnsAResponse(string hostName, IPAddress ipv4)
    {
        using var ms = new MemoryStream();
        // Header: ID=0, Flags=0x8400 (QR=1, AA=1), QD=0, AN=1, NS=0, AR=0
        ms.Write(new byte[] { 0x00, 0x00, 0x84, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00 });
        foreach (string label in hostName.Split('.'))
        {
            byte[] b = Encoding.UTF8.GetBytes(label);
            ms.WriteByte((byte)b.Length);
            ms.Write(b);
        }

        ms.WriteByte(0); // root label
        ms.Write(new byte[] { 0x00, 0x01 }); // TYPE = A
        ms.Write(new byte[] { 0x80, 0x01 }); // CLASS = IN + cache-flush
        ms.Write(new byte[] { 0x00, 0x00, 0x00, 0x78 }); // TTL = 120
        ms.Write(new byte[] { 0x00, 0x04 }); // RDLENGTH = 4
        ms.Write(ipv4.GetAddressBytes());
        return ms.ToArray();
    }

    private static int GetUnusedLoopbackPort()
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        int port = ((IPEndPoint)listener.LocalEndpoint).Port;
        listener.Stop();
        return port;
    }

    private static void Check(bool condition, string message)
    {
        if (!condition)
        {
            throw new Exception(message);
        }
    }

    private static TException ExpectThrows<TException>(Action action, string message) where TException : Exception
    {
        try
        {
            action();
        }
        catch (TException ex)
        {
            return ex;
        }
        catch (Exception other)
        {
            throw new Exception($"{message} (expected {typeof(TException).Name}, got {other.GetType().Name}: {other.Message})");
        }

        throw new Exception($"{message} (no exception thrown)");
    }

    private static async Task<TException> ExpectThrowsAsync<TException>(Func<Task> action, string message) where TException : Exception
    {
        try
        {
            await action().ConfigureAwait(false);
        }
        catch (TException ex)
        {
            return ex;
        }
        catch (Exception other)
        {
            throw new Exception($"{message} (expected {typeof(TException).Name}, got {other.GetType().Name}: {other.Message})");
        }

        throw new Exception($"{message} (no exception thrown)");
    }

    private sealed class MockTvRestServer : IAsyncDisposable
    {
        private readonly TcpListener _listener;
        private readonly CancellationTokenSource _cts = new();
        private readonly Task _loop;
        private readonly byte[] _responseBytes;

        public MockTvRestServer(string body)
        {
            byte[] bodyBytes = Encoding.UTF8.GetBytes(body);
            string headers =
                "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                $"Content-Length: {bodyBytes.Length}\r\n" +
                "Connection: close\r\n\r\n";
            byte[] headerBytes = Encoding.ASCII.GetBytes(headers);
            _responseBytes = new byte[headerBytes.Length + bodyBytes.Length];
            Buffer.BlockCopy(headerBytes, 0, _responseBytes, 0, headerBytes.Length);
            Buffer.BlockCopy(bodyBytes, 0, _responseBytes, headerBytes.Length, bodyBytes.Length);

            _listener = new TcpListener(IPAddress.Loopback, 0);
            _listener.Start();
            Port = ((IPEndPoint)_listener.LocalEndpoint).Port;
            _loop = Task.Run(() => ServeAsync(_cts.Token));
        }

        public int Port { get; }

        private async Task ServeAsync(CancellationToken ct)
        {
            while (!ct.IsCancellationRequested)
            {
                TcpClient client;
                try
                {
                    client = await _listener.AcceptTcpClientAsync(ct).ConfigureAwait(false);
                }
                catch
                {
                    break;
                }

                _ = Task.Run(async () =>
                {
                    using (client)
                    await using (NetworkStream stream = client.GetStream())
                    {
                        try
                        {
                            byte[] buf = new byte[2048];
                            _ = await stream.ReadAsync(buf, ct).ConfigureAwait(false);
                            await stream.WriteAsync(_responseBytes, ct).ConfigureAwait(false);
                            await stream.FlushAsync(ct).ConfigureAwait(false);
                        }
                        catch
                        {
                        }
                    }
                });
            }
        }

        public ValueTask DisposeAsync()
        {
            _cts.Cancel();
            try { _listener.Stop(); } catch { }
            try { _loop.Wait(TimeSpan.FromSeconds(1)); } catch { }
            _cts.Dispose();
            return ValueTask.CompletedTask;
        }
    }

    private static async Task TestReferenceCapabilityAndErrorPrecedenceAsync()
    {
        // 1. Reference Samsung daemon requiring trailing colon on "capability:"
        await using (var refServer = new MockSdbdServer { RequireTrailingColonOnCapability = true })
        {
            refServer.Capabilities.Remove("duid");
            refServer.FallbackDuid = "REFDUID77777";
            await using var client = new SdbClient("127.0.0.1", refServer.Port);
            await client.ConnectAsync().ConfigureAwait(false);
            SdbCapabilities caps = await client.GetCapabilitiesAsync().ConfigureAwait(false);
            Check(caps.PlatformVersion == "9.0", $"reference capability: platform_version got '{caps.PlatformVersion}'");

            // TvDiscovery.ProbeHostAsync must exercise 0 getduid fallback when capability: omits duid.
            DiscoveredTv probed = await TvDiscovery.ProbeHostAsync(
                "127.0.0.1",
                restPort: 1,
                heraldPort: 1,
                sdbPort: refServer.Port,
                probeSdb: true,
                localLanAddresses: new[] { "10.0.1.10" },
                requiredApiVersion: "9.0").ConfigureAwait(false);
            Check(probed.Readiness.State == TvReadinessState.Ready, $"probed readiness got {probed.Readiness.State}");
            Check(probed.Duid == "REFDUID77777", $"ProbeHostAsync DUID fallback got '{probed.Duid}'");

            // Reference SEND mode must include S_IFREG (0x8000), matching Samsung sdb 4.2.36.
            string tmpPush = Path.Combine(Path.GetTempPath(), $"herald-sdb-mode-{Guid.NewGuid():N}.bin");
            try
            {
                await File.WriteAllBytesAsync(tmpPush, Encoding.ASCII.GetBytes("ref-wire-payload")).ConfigureAwait(false);
                await client.PushFileAsync(tmpPush, "/opt/usr/home/owner/apps_rw/tmp/ref-mode.tpk").ConfigureAwait(false);
                int mode = refServer.PushedFileModes["/opt/usr/home/owner/apps_rw/tmp/ref-mode.tpk"];
                Check((mode & 0xF000) == 0x8000 && (mode & 0x0FFF) == 0x1A4,
                    $"Reference SEND mode must include S_IFREG | 0644 (0x81A4=33188), got 0x{mode:X} ({mode})");
            }
            finally
            {
                try { File.Delete(tmpPush); } catch { }
            }
        }

        // 2. Legacy daemon rejecting "capability:" and accepting "capability"
        await using (var legacyServer = new MockSdbdServer { RejectTrailingColonOnCapability = true })
        {
            await using var client = new SdbClient("127.0.0.1", legacyServer.Port);
            await client.ConnectAsync().ConfigureAwait(false);
            SdbCapabilities caps = await client.GetCapabilitiesAsync().ConfigureAwait(false);
            Check(caps.Duid == "TESTDUID0001", $"legacy capability fallback DUID got '{caps.Duid}'");
        }

        // 3. M4 regressions: error precedence & terminal failure detection
        SdbInstallResult mixed22 = SdbErrorCatalog.ParseInstallOutput("check certificate error [118, -22] Author mismatch");
        Check(!mixed22.Success, "mixed [118, -22] must fail");
        Check(mixed22.ErrorCategory == SdbErrorCatalog.CategoryAuthorCertificateMismatch,
            $"[118,-22] must take precedence over text, got {mixed22.ErrorCategory}");

        SdbInstallResult trailingErr = SdbErrorCatalog.ParseInstallOutput("val[ok]\nerror [118, -99]\n");
        Check(!trailingErr.Success, "val[ok] followed by [118, -99] must fail");
        Check(trailingErr.ErrorCode == "[118, -99]", $"trailing negative bracket code got '{trailingErr.ErrorCode}'");

        SdbInstallResult trailingWord = SdbErrorCatalog.ParseInstallOutput("val[ok]\nerror: unexpected abort\n");
        Check(!trailingWord.Success, "val[ok] followed by error must fail");

        // 4. LaunchAppAsync must fail closed on negated/error responses
        foreach (string badLaunchOut in new[]
        {
            "error: application cannot be launched\n",
            "Application was not successfully launched\n",
            "Application wasn't launched\n",
            "val[ok]\nval[fail]\n",
            "Application launch failure (pid: 123)\n",
            "Launch unsuccessful\n"
        })
        {
            await using var launchFailServer = new MockSdbdServer { LaunchOutput = badLaunchOut };
            await using var client = new SdbClient("127.0.0.1", launchFailServer.Port);
            await client.ConnectAsync().ConfigureAwait(false);
            bool threw = false;
            try
            {
                await client.LaunchAppAsync("co.tbrkr.herald.tv").ConfigureAwait(false);
            }
            catch (SdbException)
            {
                threw = true;
            }

            Check(threw, $"LaunchAppAsync must throw on '{badLaunchOut.Trim()}'");
        }
    }

    private static Task TestSdbAuthKeyAndStoreAsync()
    {
        using SdbAuthKey generated = SdbAuthKey.Generate();
        string pem = generated.ExportPkcs8Pem();
        Check(pem.Contains("BEGIN PRIVATE KEY", StringComparison.Ordinal), "Expected PKCS#8 PEM");

        using SdbAuthKey reloaded = SdbAuthKey.FromPkcs8Pem(pem);
        byte[] structA = generated.EncodeAndroidPublicKeyStruct();
        byte[] structB = reloaded.EncodeAndroidPublicKeyStruct();
        Check(structA.Length == SdbAuthKey.PublicKeyStructBytes, $"Expected 524-byte struct, got {structA.Length}");
        Check(structA.SequenceEqual(structB), "Reloaded PEM must produce identical public key struct");

        string b64 = Convert.ToBase64String(structA);
        Check(
            MockSdbdServer.TryValidateAndroidPublicKeyStruct(b64, out RSAParameters parsedParams),
            "Android RSAPublicKey struct math validation (len=64, n0inv, rr, e) failed");

        byte[] pubPayload = generated.EncodePublicKeyPayload();
        Check(pubPayload[^1] == 0, "AUTH_RSAPUBLICKEY payload must be NUL-terminated");
        string pubText = Encoding.UTF8.GetString(pubPayload, 0, pubPayload.Length - 1);
        Check(pubText == $"{b64} {SdbAuthKey.DefaultKeyComment}", "Unexpected AUTH_RSAPUBLICKEY wire format");

        // Verify prehashed SHA-1 PKCS#1 v1.5 signing matches official sdb 4.2.36 RSA_sign(NID_sha1, token, 20, ...)
        byte[] token = RandomNumberGenerator.GetBytes(SdbProtocol.AuthTokenLength);
        byte[] sig = generated.SignToken(token);
        using RSA verifier = RSA.Create();
        verifier.ImportParameters(parsedParams);
        Check(
            verifier.VerifyHash(token, sig, HashAlgorithmName.SHA1, RSASignaturePadding.Pkcs1),
            "Prehashed SHA-1 signature must verify with RSA.VerifyHash");
        Check(
            !verifier.VerifyData(token, sig, HashAlgorithmName.SHA1, RSASignaturePadding.Pkcs1),
            "Prehashed SHA-1 signature must NOT verify with double-hashed RSA.VerifyData");

        bool threwBadTokenLen = false;
        try
        {
            _ = generated.SignToken(new byte[19]);
        }
        catch (ArgumentException)
        {
            threwBadTokenLen = true;
        }
        Check(threwBadTokenLen, "SignToken must reject non-20-byte token");

        // Lazy SdbAuthKeyStore persistence, 0600 permissions, reuse, and corrupt fail-closed
        string tempDir = Path.Combine(Path.GetTempPath(), $"herald-sdb-key-test-{Guid.NewGuid():N}");
        try
        {
            Func<SdbAuthKey> lazy = SdbAuthKeyStore.CreateLazyProvider(tempDir);
            string keyPath = SdbAuthKeyStore.GetKeyPath(tempDir);
            Check(!File.Exists(keyPath), "CreateLazyProvider must not create sdb.key before invocation");

            byte[] firstStruct;
            using (SdbAuthKey k1 = lazy())
            {
                Check(File.Exists(keyPath), "First invocation must create sdb.key");
                if (!OperatingSystem.IsWindows())
                {
                    UnixFileMode mode = File.GetUnixFileMode(keyPath);
                    Check(mode == (UnixFileMode.UserRead | UnixFileMode.UserWrite), $"Expected 0600 on sdb.key, got {mode}");
                }
                firstStruct = k1.EncodeAndroidPublicKeyStruct();
            }

            using (SdbAuthKey k2 = lazy())
            {
                Check(k2.EncodeAndroidPublicKeyStruct().SequenceEqual(firstStruct), "Subsequent loads must reuse persisted sdb.key");
            }

            // Corrupt file must fail closed without overwriting
            File.WriteAllText(keyPath, "not-a-valid-pem", Encoding.UTF8);
            bool threwCorrupt = false;
            try
            {
                using SdbAuthKey _ = SdbAuthKeyStore.LoadOrCreate(tempDir);
            }
            catch (InvalidDataException)
            {
                threwCorrupt = true;
            }
            Check(threwCorrupt, "Corrupt sdb.key must throw InvalidDataException");
            Check(File.ReadAllText(keyPath, Encoding.UTF8) == "not-a-valid-pem", "Corrupt sdb.key must not be overwritten");
        }
        finally
        {
            try { if (Directory.Exists(tempDir)) Directory.Delete(tempDir, recursive: true); } catch { }
        }

        return Task.CompletedTask;
    }

    private static async Task TestSdbClientRsaAuthAsync()
    {
        // 1. No auth key provider configured -> fail closed with clear SdbException
        await using (var server = new MockSdbdServer { AuthMode = MockSdbAuthMode.RequirePublicKeyEnrollment })
        await using (var client = new SdbClient("127.0.0.1", server.Port, controlTimeout: TimeSpan.FromSeconds(3)))
        {
            SdbException ex = await ExpectThrowsAsync<SdbException>(
                () => client.ConnectAsync(),
                "AUTH challenge without provider must throw SdbException").ConfigureAwait(false);
            Check(ex.Message.Contains("AUTH", StringComparison.OrdinalIgnoreCase), $"Expected AUTH error, got: {ex.Message}");
        }

        // 2. First connect enrolls public key (AUTH_SIGNATURE -> AUTH_RSAPUBLICKEY -> CNXN);
        //    second connect succeeds directly via AUTH_SIGNATURE -> CNXN with the same persisted key
        string tempDir = Path.Combine(Path.GetTempPath(), $"herald-sdb-auth-flow-{Guid.NewGuid():N}");
        try
        {
            Func<SdbAuthKey> lazyProvider = SdbAuthKeyStore.CreateLazyProvider(tempDir);
            await using var server = new MockSdbdServer { AuthMode = MockSdbAuthMode.RequirePublicKeyEnrollment };

            await using (var firstClient = new SdbClient(
                "127.0.0.1",
                server.Port,
                controlTimeout: TimeSpan.FromSeconds(5),
                authKeyProvider: lazyProvider))
            {
                await firstClient.ConnectAsync().ConfigureAwait(false);
                string duid = await firstClient.GetDuidAsync().ConfigureAwait(false);
                Check(duid == "TESTDUID0001", $"Expected DUID after AUTH enrollment, got '{duid}'");
            }

            uint[] firstCommands = server.ObservedAuthCommands.ToArray();
            Check(
                firstCommands.Length == 2 &&
                firstCommands[0] == SdbProtocol.AuthSignature &&
                firstCommands[1] == SdbProtocol.AuthRsaPublicKey,
                $"Expected [AUTH_SIGNATURE, AUTH_RSAPUBLICKEY] on first connect, got [{string.Join(", ", firstCommands)}]");
            Check(server.AuthorizedPublicKeyBlobs.Count == 1, "Expected exactly 1 enrolled public key");

            // Switch server to RequireSignedKnownKey so enrollment is disallowed; second connect must authenticate via signature alone
            server.AuthMode = MockSdbAuthMode.RequireSignedKnownKey;
            await using (var secondClient = new SdbClient(
                "127.0.0.1",
                server.Port,
                controlTimeout: TimeSpan.FromSeconds(5),
                authKeyProvider: lazyProvider))
            {
                await secondClient.ConnectAsync().ConfigureAwait(false);
                SdbCapabilities caps = await secondClient.GetCapabilitiesAsync().ConfigureAwait(false);
                Check(caps.Duid == "TESTDUID0001", "Expected capabilities over known-key AUTH session");
            }

            uint[] allCommands = server.ObservedAuthCommands.ToArray();
            Check(
                allCommands.Length == 3 && allCommands[2] == SdbProtocol.AuthSignature,
                $"Expected third AUTH command to be AUTH_SIGNATURE only, got [{string.Join(", ", allCommands)}]");
        }
        finally
        {
            try { if (Directory.Exists(tempDir)) Directory.Delete(tempDir, recursive: true); } catch { }
        }

        // 3. Malformed token length fails closed with InvalidDataException (no retry)
        await using (var badTokenServer = new MockSdbdServer { AuthMode = MockSdbAuthMode.MalformedTokenLength })
        await using (var client = new SdbClient(
            "127.0.0.1",
            badTokenServer.Port,
            controlTimeout: TimeSpan.FromSeconds(3),
            authKeyProvider: () => SdbAuthKey.Generate()))
        {
            await ExpectThrowsAsync<InvalidDataException>(
                () => client.ConnectAsync(),
                "Malformed 4-byte AUTH_TOKEN must throw InvalidDataException").ConfigureAwait(false);
            Check(badTokenServer.TotalConnectCount == 1, "Malformed AUTH_TOKEN must not trigger connect retry");
        }

        // 4. Repeated AUTH rejection fails closed with actionable approval guidance (no retry)
        await using (var rejectServer = new MockSdbdServer { AuthMode = MockSdbAuthMode.RejectAll })
        await using (var client = new SdbClient(
            "127.0.0.1",
            rejectServer.Port,
            controlTimeout: TimeSpan.FromSeconds(3),
            authKeyProvider: () => SdbAuthKey.Generate()))
        {
            SdbException ex = await ExpectThrowsAsync<SdbException>(
                () => client.ConnectAsync(),
                "Repeated AUTH rejection must throw SdbException").ConfigureAwait(false);
            Check(
                ex.Message.Contains("approve", StringComparison.OrdinalIgnoreCase),
                $"Expected approval guidance on AUTH rejection, got: {ex.Message}");
            Check(rejectServer.TotalConnectCount == 1, "AUTH rejection must not trigger connect retry");
        }
    }

    private static async Task TestTransientConnectAndGetDuidRetriesAsync()
    {
        // 1. DropFirstConnectAttempts = 2 -> succeeds on 3rd attempt
        await using (var flakyServer = new MockSdbdServer { DropFirstConnectAttempts = 2 })
        await using (var client = new SdbClient(
            "127.0.0.1",
            flakyServer.Port,
            controlTimeout: TimeSpan.FromSeconds(5),
            connectAttempts: 3,
            connectRetryDelay: TimeSpan.FromMilliseconds(25)))
        {
            await client.ConnectAsync().ConfigureAwait(false);
            Check(flakyServer.TotalConnectCount == 3, $"Expected 3 connect attempts, got {flakyServer.TotalConnectCount}");
            string duid = await client.GetDuidAsync().ConfigureAwait(false);
            Check(duid == "TESTDUID0001", "Expected DUID after transient connect recovery");
        }

        // 2. ConnectionRefused must fail immediately without waiting through retries
        int closedPort = GetUnusedLoopbackPort();
        var sw = System.Diagnostics.Stopwatch.StartNew();
        await using (var refusedClient = new SdbClient(
            "127.0.0.1",
            closedPort,
            controlTimeout: TimeSpan.FromSeconds(5),
            connectAttempts: 3,
            connectRetryDelay: TimeSpan.FromMilliseconds(500)))
        {
            SdbException ex = await ExpectThrowsAsync<SdbException>(
                () => refusedClient.ConnectAsync(),
                "ConnectionRefused must throw SdbException").ConfigureAwait(false);
            sw.Stop();
            Check(ex.Message.Contains("refused", StringComparison.OrdinalIgnoreCase), $"Expected refused error, got: {ex.Message}");
            Check(sw.Elapsed < TimeSpan.FromMilliseconds(800), $"ConnectionRefused should not sleep for retries (took {sw.ElapsedMilliseconds}ms)");
        }

        // 3. Empty first `0 getduid` reply retries once and succeeds on 2nd shell call
        await using (var emptyDuidServer = new MockSdbdServer { FallbackDuid = "RETRYDUID888", EmptyFirstGetDuid = true })
        {
            emptyDuidServer.Capabilities.Remove("duid");
            await using var client = new SdbClient("127.0.0.1", emptyDuidServer.Port, controlTimeout: TimeSpan.FromSeconds(5));
            await client.ConnectAsync().ConfigureAwait(false);
            string duid = await client.GetDuidAsync().ConfigureAwait(false);
            Check(duid == "RETRYDUID888", $"Expected RETRYDUID888 on second getduid attempt, got '{duid}'");
            int getDuidCalls = emptyDuidServer.ExecutedDestinations.Count(d => d == "shell:0 getduid");
            Check(getDuidCalls == 2, $"Expected exactly 2 getduid attempts, got {getDuidCalls}");
        }
    }

    private static Task TestRtlReversedIpAndClockHintAsync()
    {
        // Pure helper checks (RFC 5737 / 10.* only)
        Check(TvReadinessEvaluator.TryReverseIpv4("192.0.2.50", out string rev) && rev == "50.2.0.192", "TryReverseIpv4 mismatch");
        Check(!TvReadinessEvaluator.TryReverseIpv4("not-an-ip", out _), "TryReverseIpv4 must reject non-IPv4");
        Check(TvReadinessEvaluator.IsReversedIpv4("50.2.0.192", "192.0.2.50"), "Expected reversed IPv4 match");
        Check(!TvReadinessEvaluator.IsReversedIpv4("10.1.1.10", "10.1.1.10"), "Palindromic IPv4 must NOT be flagged as reversed");
        Check(!TvReadinessEvaluator.IsReversedIpv4("192.0.2.50", "192.0.2.50"), "Exact IPv4 match must NOT be flagged as reversed");

        string fwdBoxes = TvReadinessEvaluator.FormatIpBoxes("192.0.2.50", reversed: false);
        string revBoxes = TvReadinessEvaluator.FormatIpBoxes("192.0.2.50", reversed: true);
        Check(fwdBoxes == "\u2066192 | 0 | 2 | 50\u2069", $"Unexpected forward boxes: {fwdBoxes}");
        Check(revBoxes == "\u206650 | 2 | 0 | 192\u2069", $"Unexpected reversed boxes: {revBoxes}");

        // Reversed Host PC IP -> WrongHostIp with RTL-specific summary and LRI/PDI box guidance
        var rtlRest = new TvRestInfo("Living Room TV", "QN65TEST", "Tizen", "1", "50.2.0.192", null, "on", "uuid:rtl");
        TvReadinessReport rtlReport = TvReadinessEvaluator.Evaluate(
            rtlRest,
            sdbCapabilities: null,
            heraldInfo: null,
            localIps: new[] { "192.0.2.50" },
            requiredApiVersion: "9.0",
            preferredHostIp: "192.0.2.50");
        Check(rtlReport.State == TvReadinessState.WrongHostIp, $"Expected WrongHostIp, got {rtlReport.State}");
        Check(rtlReport.DetectedHostIp == "192.0.2.50", "DetectedHostIp should be the forward host IP");
        Check(rtlReport.Summary.Contains("reverse order", StringComparison.OrdinalIgnoreCase), $"Expected reverse-order summary, got: {rtlReport.Summary}");
        Check(rtlReport.Summary.Contains("right-to-left", StringComparison.OrdinalIgnoreCase), "Summary must explain RTL menu quirk");
        Check(rtlReport.Instructions.Any(s => s.Contains(revBoxes, StringComparison.Ordinal) && s.Contains(fwdBoxes, StringComparison.Ordinal)),
            "RTL instructions must include both U+2066-isolated reversed and forward IP boxes");

        // Palindromic IP matching local host is NeedsRebootOrBlocked (not reversed WrongHostIp)
        var palRest = new TvRestInfo("PalTV", "QN65TEST", "Tizen", "1", "10.1.1.10", null, "on", "uuid:pal");
        TvReadinessReport palReport = TvReadinessEvaluator.Evaluate(
            palRest,
            sdbCapabilities: null,
            heraldInfo: null,
            localIps: new[] { "10.1.1.10" },
            requiredApiVersion: "9.0",
            preferredHostIp: "10.1.1.10");
        Check(palReport.State == TvReadinessState.NeedsRebootOrBlocked, $"Palindromic matching IP should be NeedsRebootOrBlocked, got {palReport.State}");

        // [118, -12] TV date/time clock-skew hint + standalone "Invalid format of certificate in signature"
        SdbInstallResult certCode = SdbErrorCatalog.ParseInstallOutput("install failed[118, -12]");
        Check(!certCode.Success && certCode.ErrorCategory == SdbErrorCatalog.CategoryCertificateOrAccountMismatch, "Expected [118, -12] category");
        Check(certCode.UserGuidance.Contains("date and time", StringComparison.OrdinalIgnoreCase) &&
              certCode.UserGuidance.Contains("1970", StringComparison.Ordinal),
            $"Expected TV clock-skew guidance on [118, -12], got: {certCode.UserGuidance}");

        SdbInstallResult certTextOnly = SdbErrorCatalog.ParseInstallOutput("install failed: Invalid format of certificate in signature");
        Check(!certTextOnly.Success &&
              certTextOnly.ErrorCode == "[118, -12]" &&
              certTextOnly.ErrorCategory == SdbErrorCatalog.CategoryCertificateOrAccountMismatch,
            $"Standalone 'Invalid format of certificate in signature' must classify as [118, -12], got {certTextOnly.ErrorCode}/{certTextOnly.ErrorCategory}");

        return Task.CompletedTask;
    }

    private static async Task TestLaunchNumericErrorsAndDetailedProbeAsync()
    {
        // 1. Numeric failure codes in `0 execute` output must reject even if "launched" or a PID appears.
        await using (var sdbServer = new MockSdbdServer())
        {
            sdbServer.CustomShellHandler = cmd =>
            {
                if (cmd == "0 execute co.tbrkr.herald.bracket") return "launched [118, -11]\n";
                if (cmd == "0 execute co.tbrkr.herald.cmdret") return "pid = 4321\ncmd_ret:-1\n";
                if (cmd == "0 execute co.tbrkr.herald.cmdret01") return "pid = 3319\ncmd_ret:01\n";
                if (cmd == "0 execute co.tbrkr.herald.cmdretp1") return "pid = 3319\ncmd_ret:+1\n";
                if (cmd == "0 execute co.tbrkr.herald.partialpid") return "pid=123abc\n";
                if (cmd == "0 execute co.tbrkr.herald.negzero") return "... successfully launched pid = 3319\ncmd_ret:-0\n";
                if (cmd == "0 execute co.tbrkr.herald.ok") return "... successfully launched pid = 3319 with debug 0\n";
                return "closed\n";
            };
            sdbServer.CustomAppId2PidHandler = async (appId, ct) =>
            {
                if (appId == "co.tbrkr.herald.wasfalse") return "WAS_FALSE pid[1234]\n";
                if (appId == "co.tbrkr.herald.stall")
                {
                    await Task.Delay(TimeSpan.FromSeconds(10), ct).ConfigureAwait(false);
                    return "9999\n";
                }
                return null;
            };
            await using var client = new SdbClient("127.0.0.1", sdbServer.Port, controlTimeout: TimeSpan.FromSeconds(5));
            await client.ConnectAsync().ConfigureAwait(false);

            foreach (string badApp in new[]
            {
                "co.tbrkr.herald.bracket",
                "co.tbrkr.herald.cmdret",
                "co.tbrkr.herald.cmdret01",
                "co.tbrkr.herald.cmdretp1",
                "co.tbrkr.herald.partialpid"
            })
            {
                bool threw = false;
                try { _ = await client.LaunchAppAsync(badApp).ConfigureAwait(false); }
                catch (SdbException) { threw = true; }
                Check(threw, $"LaunchAppAsync must fail closed for '{badApp}'");
            }

            int? goodPid = await client.LaunchAppAsync("co.tbrkr.herald.ok").ConfigureAwait(false);
            Check(goodPid == 3319, $"Expected PID 3319, got {goodPid}");

            int? negZeroPid = await client.LaunchAppAsync("co.tbrkr.herald.negzero").ConfigureAwait(false);
            Check(negZeroPid == 3319, $"cmd_ret:-0 must parse as 0 (success), got {negZeroPid}");

            // Passive appid2pid returns null cleanly when refused/empty or when explicit WAS_FALSE failure appears.
            int? missingPid = await client.TryGetRunningPidAsync("co.tbrkr.herald.tv").ConfigureAwait(false);
            Check(missingPid is null, $"Expected null appid2pid on refused stream, got {missingPid}");
            int? wasFalsePid = await client.TryGetRunningPidAsync("co.tbrkr.herald.wasfalse").ConfigureAwait(false);
            Check(wasFalsePid is null, $"Expected null appid2pid on WAS_FALSE pid[1234], got {wasFalsePid}");
        }

        // 1b. Passive appid2pid must still enforce the 2-second limit when ControlTimeout is TimeSpan.Zero.
        await using (var stallServer = new MockSdbdServer())
        {
            stallServer.CustomAppId2PidHandler = async (_, ct) =>
            {
                await Task.Delay(TimeSpan.FromSeconds(10), ct).ConfigureAwait(false);
                return "9999\n";
            };
            await using var zeroTimeoutClient = new SdbClient("127.0.0.1", stallServer.Port, controlTimeout: TimeSpan.Zero);
            await zeroTimeoutClient.ConnectAsync().ConfigureAwait(false);
            var sw = System.Diagnostics.Stopwatch.StartNew();
            using var outerCts = new CancellationTokenSource(TimeSpan.FromSeconds(5));
            int? stalledPid = await zeroTimeoutClient.TryGetRunningPidAsync("co.tbrkr.herald.stall", outerCts.Token).ConfigureAwait(false);
            sw.Stop();
            Check(stalledPid is null, "Stalled passive appid2pid must return null");
            Check(!outerCts.IsCancellationRequested && sw.Elapsed < TimeSpan.FromSeconds(4),
                $"Passive appid2pid with ControlTimeout=0 must time out at ~2s, elapsed={sw.ElapsedMilliseconds}ms");
        }

        // 2. Platform normalization handles tizen_5.5 and rejects prose (including numeric-leading prose).
        Check(TvReadinessEvaluator.TryNormalizeTizenPlatformVersion("tizen_5.5", out string n1) && n1 == "5.5", "tizen_5.5 normalization");
        Check(TvReadinessEvaluator.ComparePlatformVersions("tizen_5.5", "4.0") > 0, "tizen_5.5 > 4.0");
        Check(!TvReadinessEvaluator.TryNormalizeTizenPlatformVersion("Tizen 5.5", out _), "prose rejected");
        Check(!TvReadinessEvaluator.TryNormalizeTizenPlatformVersion("5.5 not supported", out _), "numeric-leading prose rejected");
        Check(!TvReadinessEvaluator.TryNormalizeTizenPlatformVersion("tizen-5.5 invalid version", out _), "prefixed trailing prose rejected");

        // 2b. Bracketed PID parsing requires a matching closing ']'.
        Check(SdbClient.TryParseLaunchedPid("pid[1234]", out int bracketPid) && bracketPid == 1234, "pid[1234] accepted");
        Check(!SdbClient.TryParseLaunchedPid("pid[1234", out _), "unclosed pid[1234 rejected");
        Check(!SdbClient.TryParseLaunchedPid("pid[1234)", out _), "mismatched pid[1234) rejected");
        Check(!SdbClient.TryParseLaunchedPid("pid[1234 debug", out _), "unclosed pid[1234 debug rejected");

        // 3. Detailed HTTPS probe classifies refused, wrong_app, cert_mismatch, and ok accurately.
        int closedPort;
        using (var tmp = new TcpListener(IPAddress.Loopback, 0))
        {
            tmp.Start();
            closedPort = ((IPEndPoint)tmp.LocalEndpoint).Port;
        }
        HeraldProbeResult refused = await TvDiscovery.ProbeHeraldDetailedAsync("127.0.0.1", closedPort, TimeSpan.FromSeconds(2)).ConfigureAwait(false);
        Check(refused.Info is null && refused.Outcome == HeraldProbeOutcome.ConnectionRefused,
            $"Expected connection_refused on closed port, got {refused.Outcome}");

        await using (var wrongAppServer = new MockHeraldHttpsServer(tamperCertSha: false, appName: "other"))
        {
            HeraldProbeResult wrong = await TvDiscovery.ProbeHeraldDetailedAsync("127.0.0.1", wrongAppServer.Port, TimeSpan.FromSeconds(3)).ConfigureAwait(false);
            Check(wrong.Info is null && wrong.Outcome == HeraldProbeOutcome.WrongApp && wrong.HttpStatus == 200,
                $"Expected wrong_app, got {wrong.Outcome} (http={wrong.HttpStatus})");
        }

        await using (var badCertServer = new MockHeraldHttpsServer(tamperCertSha: true, appName: "herald"))
        {
            HeraldProbeResult badCert = await TvDiscovery.ProbeHeraldDetailedAsync("127.0.0.1", badCertServer.Port, TimeSpan.FromSeconds(3)).ConfigureAwait(false);
            Check(badCert.Info is null && badCert.Outcome == HeraldProbeOutcome.CertMismatch && badCert.HttpStatus == 200,
                $"Expected cert_mismatch, got {badCert.Outcome} (http={badCert.HttpStatus})");
        }

        await using (var okServer = new MockHeraldHttpsServer(tamperCertSha: false, appName: "herald"))
        {
            HeraldProbeResult ok = await TvDiscovery.ProbeHeraldDetailedAsync("127.0.0.1", okServer.Port, TimeSpan.FromSeconds(3)).ConfigureAwait(false);
            Check(ok.Info is not null && ok.Outcome == HeraldProbeOutcome.Ok && ok.HttpStatus == 200,
                $"Expected ok, got {ok.Outcome} (http={ok.HttpStatus})");
        }
    }

    private sealed class MockHeraldHttpsServer : IAsyncDisposable
    {
        private readonly TcpListener _listener;
        private readonly X509Certificate2 _cert;
        private readonly CancellationTokenSource _cts = new();
        private readonly Task _loop;
        private readonly byte[] _responseBytes;

        public MockHeraldHttpsServer(bool tamperCertSha, string appName)
        {
            _cert = CreateEphemeralSelfSignedCert();
            CertSha256 = Convert.ToHexString(SHA256.HashData(_cert.RawData)).ToLowerInvariant();
            string reportedSha = tamperCertSha
                ? new string('0', 64)
                : CertSha256;

            string body = "{" +
                          "\"ok\":true," +
                          $"\"app\":\"{appName}\"," +
                          "\"version\":\"0.5.0\"," +
                          "\"edition\":\"tizen\"," +
                          "\"api\":2," +
                          "\"tls\":true," +
                          $"\"cert_sha256\":\"{reportedSha}\"," +
                          "\"pin_sha256\":\"dGVzdHBpbg==\"," +
                          "\"id\":\"11111111-2222-3333-4444-555555555555\"," +
                          "\"name\":\"Test Herald TV\"," +
                          "\"model\":\"QN65TEST\"," +
                          "\"pairing\":true," +
                          "\"companion_v1\":true" +
                          "}";

            byte[] bodyBytes = Encoding.UTF8.GetBytes(body);
            string headers =
                "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                $"Content-Length: {bodyBytes.Length}\r\n" +
                "Connection: close\r\n\r\n";
            byte[] headerBytes = Encoding.ASCII.GetBytes(headers);
            _responseBytes = new byte[headerBytes.Length + bodyBytes.Length];
            Buffer.BlockCopy(headerBytes, 0, _responseBytes, 0, headerBytes.Length);
            Buffer.BlockCopy(bodyBytes, 0, _responseBytes, headerBytes.Length, bodyBytes.Length);

            _listener = new TcpListener(IPAddress.Loopback, 0);
            _listener.Start();
            Port = ((IPEndPoint)_listener.LocalEndpoint).Port;
            _loop = Task.Run(() => ServeAsync(_cts.Token));
        }

        public int Port { get; }
        public string CertSha256 { get; }

        private async Task ServeAsync(CancellationToken ct)
        {
            while (!ct.IsCancellationRequested)
            {
                TcpClient client;
                try
                {
                    client = await _listener.AcceptTcpClientAsync(ct).ConfigureAwait(false);
                }
                catch
                {
                    break;
                }

                _ = Task.Run(async () =>
                {
                    using (client)
                    await using (NetworkStream netStream = client.GetStream())
                    await using (var ssl = new SslStream(netStream, leaveInnerStreamOpen: false))
                    {
                        try
                        {
                            await ssl.AuthenticateAsServerAsync(
                                _cert,
                                clientCertificateRequired: false,
                                enabledSslProtocols: SslProtocols.Tls12 | SslProtocols.Tls13,
                                checkCertificateRevocation: false).ConfigureAwait(false);
                            byte[] buf = new byte[2048];
                            _ = await ssl.ReadAsync(buf, ct).ConfigureAwait(false);
                            await ssl.WriteAsync(_responseBytes, ct).ConfigureAwait(false);
                            await ssl.FlushAsync(ct).ConfigureAwait(false);
                        }
                        catch
                        {
                        }
                    }
                });
            }
        }

        private static X509Certificate2 CreateEphemeralSelfSignedCert()
        {
            using var ecdsa = ECDsa.Create(ECCurve.NamedCurves.nistP256);
            var req = new CertificateRequest("CN=Herald", ecdsa, HashAlgorithmName.SHA256);
            req.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, true));
            req.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature, true));
            req.CertificateExtensions.Add(new X509EnhancedKeyUsageExtension(
                new OidCollection { new Oid("1.3.6.1.5.5.7.3.1") },
                false));

            DateTimeOffset now = DateTimeOffset.UtcNow;
            using X509Certificate2 created = req.CreateSelfSigned(now.AddDays(-1), now.AddDays(30));
            byte[] pfx = created.Export(X509ContentType.Pfx, string.Empty);
            return new X509Certificate2(pfx, string.Empty, X509KeyStorageFlags.Exportable | X509KeyStorageFlags.EphemeralKeySet);
        }

        public ValueTask DisposeAsync()
        {
            _cts.Cancel();
            try { _listener.Stop(); } catch { }
            try { _loop.Wait(TimeSpan.FromSeconds(1)); } catch { }
            _cert.Dispose();
            _cts.Dispose();
            return ValueTask.CompletedTask;
        }
    }
}
