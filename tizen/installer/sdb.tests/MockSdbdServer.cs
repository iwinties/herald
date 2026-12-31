using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Globalization;
using System.Net;
using System.Net.Sockets;
using System.Numerics;
using System.Security.Cryptography;
using System.Text;

namespace Herald.TizenInstaller.Sdb.Tests;

public enum MockSdbAuthMode
{
    None,
    RejectAll,
    MalformedTokenLength,
    RequireSignedKnownKey,
    RequirePublicKeyEnrollment
}

/// <summary>
/// Loopback TCP mock Samsung Tizen <c>sdbd</c> server implementing the 24-byte SDB wire protocol
/// for deterministic offline unit and integration tests.
/// </summary>
public sealed class MockSdbdServer : IAsyncDisposable, IDisposable
{
    private readonly TcpListener _listener;
    private readonly CancellationTokenSource _cts = new();
    private readonly Task _acceptLoop;
    private readonly ConcurrentBag<Task> _clientTasks = new();
    private int _maxObservedWrteBytes;
    private int _remainingConnectDrops;
    private int _totalConnectCount;
    private int _emptyGetDuidRemaining;
    private bool _disposed;

    public MockSdbdServer()
    {
        Capabilities = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase)
        {
            ["secure_protocol"] = "disabled",
            ["filesync_support"] = "pushpull",
            ["cpu_arch"] = "armv7",
            ["sdk_toolpath"] = "/home/owner/share/tmp/sdk_tools",
            ["profile_name"] = "tv",
            ["platform_version"] = "9.0",
            ["sdbd_version"] = "2.2.31",
            ["duid"] = "TESTDUID0001",
            ["model_name"] = "QN65TEST"
        };

        _listener = new TcpListener(IPAddress.Loopback, 0);
        _listener.Start();
        Port = ((IPEndPoint)_listener.LocalEndpoint).Port;
        _acceptLoop = Task.Run(() => AcceptLoopAsync(_cts.Token));
    }

    public int Port { get; }
    public uint ServerMaxData { get; set; } = SdbProtocol.MaxData;
    public string Banner { get; set; } = "device::ro.product.name=SamsungTV;ro.product.model=QN65TEST\0";
    public bool DropOnConnect { get; set; }
    public int DropFirstConnectAttempts
    {
        get => Volatile.Read(ref _remainingConnectDrops);
        set => Interlocked.Exchange(ref _remainingConnectDrops, value);
    }
    public int TotalConnectCount => Volatile.Read(ref _totalConnectCount);
    public bool SendAuthInsteadOfCnxn { get; set; }
    public MockSdbAuthMode AuthMode { get; set; } = MockSdbAuthMode.None;
    public bool EmptyFirstGetDuid
    {
        get => Volatile.Read(ref _emptyGetDuidRemaining) > 0;
        set => Interlocked.Exchange(ref _emptyGetDuidRemaining, value ? 1 : 0);
    }
    public bool FragmentServerWrites { get; set; }
    public ConcurrentDictionary<string, byte> AuthorizedPublicKeyBlobs { get; } = new(StringComparer.Ordinal);
    public ConcurrentQueue<uint> ObservedAuthCommands { get; } = new();

    public Dictionary<string, string> Capabilities { get; }
    public string FallbackDuid { get; set; } = "FALLBACKDUID99";
    public string AppListOutput { get; set; } =
        "app_title = 'Herald'   app_tizen_id = 'co.tbrkr.herald.tv'   pkg_id = 'co.tbrkr.herald'\n" +
        "'Sample App' 'org1234567.Sample'\n";
    public string PkgCmdListOutput { get; set; } =
        "pkg_type [tpk]\tpkgid [co.tbrkr.herald]\tname [Herald]\tversion [0.5.0]\n";
    public string InstallOutput { get; set; } = "install completed\n";
    public string UninstallOutput { get; set; } = "uninstall completed\n";
    public string LaunchOutput { get; set; } = "successfully launched (pid: 4242)\n";

    public bool RejectVdAppInstall { get; set; }
    public bool RejectVdAppInstallWithClse { get; set; }
    public bool RejectVdAppUninstall { get; set; }
    public bool RejectRmFile { get; set; }
    public bool RequireTrailingColonOnCapability { get; set; }
    public bool RejectTrailingColonOnCapability { get; set; }
    public string? SyncFailMessage { get; set; }
    public Func<string, string>? CustomShellHandler { get; set; }
    public Func<string, CancellationToken, Task<string?>>? CustomAppId2PidHandler { get; set; }

    public ConcurrentDictionary<string, byte[]> PushedFiles { get; } = new(StringComparer.Ordinal);
    public ConcurrentDictionary<string, int> PushedFileModes { get; } = new(StringComparer.Ordinal);
    public ConcurrentDictionary<string, uint> PushedFileMtimes { get; } = new(StringComparer.Ordinal);
    public ConcurrentQueue<string> ExecutedDestinations { get; } = new();
    public ConcurrentQueue<string> RemovedFiles { get; } = new();
    public int MaxObservedWrteBytes => Volatile.Read(ref _maxObservedWrteBytes);

    private async Task AcceptLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            TcpClient client;
            try
            {
                client = await _listener.AcceptTcpClientAsync(ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }
            catch (SocketException)
            {
                break;
            }

            client.NoDelay = true;
            _clientTasks.Add(Task.Run(() => HandleClientAsync(client, ct)));
        }
    }

    private async Task HandleClientAsync(TcpClient client, CancellationToken ct)
    {
        using (client)
        await using (NetworkStream stream = client.GetStream())
        {
            try
            {
                Interlocked.Increment(ref _totalConnectCount);
                SdbMessage? first = await SdbProtocol.ReadMessageAsync(stream, ct).ConfigureAwait(false);
                if (first is null || first.Command != SdbCommand.CNXN)
                {
                    return;
                }

                if (DropOnConnect)
                {
                    return;
                }

                if (ConsumeTransientConnectDrop())
                {
                    return;
                }

                if (SendAuthInsteadOfCnxn)
                {
                    await SdbProtocol.WriteMessageAsync(
                        stream,
                        new SdbMessage(SdbCommand.AUTH, SdbProtocol.AuthToken, 0, new byte[] { 1, 2, 3, 4 }),
                        ct).ConfigureAwait(false);
                    return;
                }

                if (AuthMode != MockSdbAuthMode.None)
                {
                    bool authorized = await HandleMockAuthAsync(stream, ct).ConfigureAwait(false);
                    if (!authorized)
                    {
                        return;
                    }
                }

                int negotiatedMax = Math.Clamp(
                    (int)Math.Min(ServerMaxData, first.Arg1),
                    SdbProtocol.MinMaxData,
                    SdbProtocol.MaxData);

                byte[] bannerBytes = Encoding.UTF8.GetBytes(Banner);
                await SdbProtocol.WriteMessageAsync(
                    stream,
                    new SdbMessage(SdbCommand.CNXN, SdbProtocol.ProtocolVersion, ServerMaxData, bannerBytes),
                    ct).ConfigureAwait(false);

                uint nextRemoteId = 100;

                while (!ct.IsCancellationRequested)
                {
                    SdbMessage? msg = await SdbProtocol.ReadMessageAsync(stream, ct).ConfigureAwait(false);
                    if (msg is null)
                    {
                        break;
                    }

                    if (msg.Command != SdbCommand.OPEN)
                    {
                        // Ignore CLSE/OKAY from previously closed streams.
                        continue;
                    }

                    uint clientLocalId = msg.Arg0;
                    string destination = msg.GetPayloadUtf8(trimNullTerminator: true);
                    ExecutedDestinations.Enqueue(destination);

                    if (RejectVdAppInstallWithClse &&
                        destination.StartsWith("shell:0 vd_appinstall", StringComparison.Ordinal))
                    {
                        await SdbProtocol.WriteMessageAsync(
                            stream,
                            new SdbMessage(SdbCommand.CLSE, 0, clientLocalId),
                            ct).ConfigureAwait(false);
                        continue;
                    }

                    if ((RequireTrailingColonOnCapability && string.Equals(destination, "capability", StringComparison.Ordinal)) ||
                        (RejectTrailingColonOnCapability && string.Equals(destination, "capability:", StringComparison.Ordinal)))
                    {
                        await SdbProtocol.WriteMessageAsync(
                            stream,
                            new SdbMessage(SdbCommand.CLSE, 0, clientLocalId),
                            ct).ConfigureAwait(false);
                        continue;
                    }

                    uint serverRemoteId = ++nextRemoteId;
                    await SdbProtocol.WriteMessageAsync(
                        stream,
                        new SdbMessage(SdbCommand.OKAY, serverRemoteId, clientLocalId),
                        ct).ConfigureAwait(false);

                    if (string.Equals(destination, "capability:", StringComparison.Ordinal) ||
                        string.Equals(destination, "capability", StringComparison.Ordinal))
                    {
                        var sb = new StringBuilder();
                        foreach (KeyValuePair<string, string> kv in Capabilities)
                        {
                            sb.Append(kv.Key).Append(':').Append(kv.Value).Append('\n');
                        }

                        await SendStreamPayloadAndCloseAsync(
                            stream,
                            serverRemoteId,
                            clientLocalId,
                            Encoding.UTF8.GetBytes(sb.ToString()),
                            negotiatedMax,
                            ct).ConfigureAwait(false);
                    }
                    else if (string.Equals(destination, "sync:", StringComparison.Ordinal))
                    {
                        await HandleSyncStreamAsync(stream, serverRemoteId, clientLocalId, negotiatedMax, ct)
                            .ConfigureAwait(false);
                    }
                    else if (destination.StartsWith("shell:", StringComparison.Ordinal))
                    {
                        string cmd = destination.Substring("shell:".Length);
                        string output = ExecuteMockShell(cmd);
                        await SendStreamPayloadAndCloseAsync(
                            stream,
                            serverRemoteId,
                            clientLocalId,
                            Encoding.UTF8.GetBytes(output),
                            negotiatedMax,
                            ct).ConfigureAwait(false);
                    }
                    else if (destination.StartsWith("appid2pid:", StringComparison.Ordinal) &&
                             CustomAppId2PidHandler is not null)
                    {
                        string appId = destination.Substring("appid2pid:".Length);
                        string? response = await CustomAppId2PidHandler(appId, ct).ConfigureAwait(false);
                        if (response is null)
                        {
                            await SdbProtocol.WriteMessageAsync(
                                stream,
                                new SdbMessage(SdbCommand.CLSE, serverRemoteId, clientLocalId),
                                ct).ConfigureAwait(false);
                        }
                        else
                        {
                            await SendStreamPayloadAndCloseAsync(
                                stream,
                                serverRemoteId,
                                clientLocalId,
                                Encoding.UTF8.GetBytes(response),
                                negotiatedMax,
                                ct).ConfigureAwait(false);
                        }
                    }
                    else
                    {
                        await SdbProtocol.WriteMessageAsync(
                            stream,
                            new SdbMessage(SdbCommand.CLSE, serverRemoteId, clientLocalId),
                            ct).ConfigureAwait(false);
                    }
                }
            }
            catch (OperationCanceledException)
            {
            }
            catch (IOException)
            {
            }
            catch (ObjectDisposedException)
            {
            }
        }
    }

    private async Task SendStreamPayloadAndCloseAsync(
        Stream stream,
        uint serverRemoteId,
        uint clientLocalId,
        byte[] payload,
        int negotiatedMax,
        CancellationToken ct)
    {
        int maxChunk = FragmentServerWrites ? Math.Min(17, negotiatedMax) : negotiatedMax;
        int offset = 0;

        while (offset < payload.Length)
        {
            int len = Math.Min(maxChunk, payload.Length - offset);
            byte[] slice = new byte[len];
            Buffer.BlockCopy(payload, offset, slice, 0, len);

            await SdbProtocol.WriteMessageAsync(
                stream,
                new SdbMessage(SdbCommand.WRTE, serverRemoteId, clientLocalId, slice),
                ct).ConfigureAwait(false);

            bool acked = false;
            while (!acked)
            {
                SdbMessage? reply = await SdbProtocol.ReadMessageAsync(stream, ct).ConfigureAwait(false);
                if (reply is null)
                {
                    return;
                }

                if (reply.Arg0 == clientLocalId && reply.Arg1 == serverRemoteId)
                {
                    if (reply.Command == SdbCommand.OKAY)
                    {
                        acked = true;
                    }
                    else if (reply.Command == SdbCommand.CLSE)
                    {
                        await SdbProtocol.WriteMessageAsync(
                            stream,
                            new SdbMessage(SdbCommand.CLSE, serverRemoteId, clientLocalId),
                            ct).ConfigureAwait(false);
                        return;
                    }
                }
            }

            offset += len;
        }

        await SdbProtocol.WriteMessageAsync(
            stream,
            new SdbMessage(SdbCommand.CLSE, serverRemoteId, clientLocalId),
            ct).ConfigureAwait(false);
    }

    private async Task HandleSyncStreamAsync(
        Stream stream,
        uint serverRemoteId,
        uint clientLocalId,
        int negotiatedMax,
        CancellationToken ct)
    {
        var buffer = new List<byte>();
        bool clientClosed = false;

        async Task<byte[]?> ReadSyncBytesAsync(int count)
        {
            while (buffer.Count < count)
            {
                if (clientClosed)
                {
                    return null;
                }

                SdbMessage? msg = await SdbProtocol.ReadMessageAsync(stream, ct).ConfigureAwait(false);
                if (msg is null)
                {
                    clientClosed = true;
                    return null;
                }

                if (msg.Arg0 != clientLocalId || msg.Arg1 != serverRemoteId)
                {
                    continue;
                }

                if (msg.Command == SdbCommand.WRTE)
                {
                    RecordMaxWrte(msg.Payload.Length);
                    if (msg.Payload.Length > 0)
                    {
                        buffer.AddRange(msg.Payload);
                    }

                    await SdbProtocol.WriteMessageAsync(
                        stream,
                        new SdbMessage(SdbCommand.OKAY, serverRemoteId, clientLocalId),
                        ct).ConfigureAwait(false);
                }
                else if (msg.Command == SdbCommand.CLSE)
                {
                    clientClosed = true;
                    await SdbProtocol.WriteMessageAsync(
                        stream,
                        new SdbMessage(SdbCommand.CLSE, serverRemoteId, clientLocalId),
                        ct).ConfigureAwait(false);
                    return null;
                }
            }

            byte[] result = buffer.GetRange(0, count).ToArray();
            buffer.RemoveRange(0, count);
            return result;
        }

        string? currentPath = null;
        int currentMode = 0;
        MemoryStream? currentFile = null;

        try
        {
            while (!ct.IsCancellationRequested)
            {
                byte[]? header = await ReadSyncBytesAsync(8).ConfigureAwait(false);
                if (header is null)
                {
                    break;
                }

                string tag = Encoding.ASCII.GetString(header, 0, 4);
                uint arg = BinaryPrimitives.ReadUInt32LittleEndian(header.AsSpan(4, 4));

                if (string.Equals(tag, "SEND", StringComparison.Ordinal))
                {
                    byte[]? specBytes = await ReadSyncBytesAsync((int)arg).ConfigureAwait(false);
                    if (specBytes is null)
                    {
                        break;
                    }

                    string spec = Encoding.UTF8.GetString(specBytes);
                    int comma = spec.LastIndexOf(',');
                    currentPath = comma > 0 ? spec.Substring(0, comma) : spec;
                    currentMode = comma > 0 &&
                                  int.TryParse(spec.Substring(comma + 1), NumberStyles.Integer, CultureInfo.InvariantCulture, out int parsedMode)
                        ? parsedMode
                        : 0;
                    currentFile?.Dispose();
                    currentFile = new MemoryStream();
                }
                else if (string.Equals(tag, "DATA", StringComparison.Ordinal))
                {
                    byte[]? chunk = await ReadSyncBytesAsync((int)arg).ConfigureAwait(false);
                    if (chunk is null)
                    {
                        break;
                    }

                    currentFile?.Write(chunk, 0, chunk.Length);
                }
                else if (string.Equals(tag, "DONE", StringComparison.Ordinal))
                {
                    byte[] replyBytes;
                    if (!string.IsNullOrEmpty(SyncFailMessage))
                    {
                        byte[] errBytes = Encoding.UTF8.GetBytes(SyncFailMessage);
                        replyBytes = new byte[8 + errBytes.Length];
                        Encoding.ASCII.GetBytes("FAIL", replyBytes.AsSpan(0, 4));
                        BinaryPrimitives.WriteUInt32LittleEndian(replyBytes.AsSpan(4, 4), (uint)errBytes.Length);
                        Buffer.BlockCopy(errBytes, 0, replyBytes, 8, errBytes.Length);
                    }
                    else
                    {
                        if (currentPath is not null && currentFile is not null)
                        {
                            PushedFiles[currentPath] = currentFile.ToArray();
                            PushedFileModes[currentPath] = currentMode;
                            PushedFileMtimes[currentPath] = arg;
                        }

                        replyBytes = new byte[8];
                        Encoding.ASCII.GetBytes("OKAY", replyBytes.AsSpan(0, 4));
                        BinaryPrimitives.WriteUInt32LittleEndian(replyBytes.AsSpan(4, 4), 0u);
                    }

                    await SdbProtocol.WriteMessageAsync(
                        stream,
                        new SdbMessage(SdbCommand.WRTE, serverRemoteId, clientLocalId, replyBytes),
                        ct).ConfigureAwait(false);

                    // Wait for client's OKAY or CLSE.
                    while (!ct.IsCancellationRequested)
                    {
                        SdbMessage? ack = await SdbProtocol.ReadMessageAsync(stream, ct).ConfigureAwait(false);
                        if (ack is null)
                        {
                            return;
                        }

                        if (ack.Arg0 == clientLocalId && ack.Arg1 == serverRemoteId)
                        {
                            if (ack.Command == SdbCommand.OKAY)
                            {
                                break;
                            }

                            if (ack.Command == SdbCommand.CLSE)
                            {
                                await SdbProtocol.WriteMessageAsync(
                                    stream,
                                    new SdbMessage(SdbCommand.CLSE, serverRemoteId, clientLocalId),
                                    ct).ConfigureAwait(false);
                                return;
                            }
                        }
                    }
                }
                else if (string.Equals(tag, "QUIT", StringComparison.Ordinal))
                {
                    await SdbProtocol.WriteMessageAsync(
                        stream,
                        new SdbMessage(SdbCommand.CLSE, serverRemoteId, clientLocalId),
                        ct).ConfigureAwait(false);
                    break;
                }
            }
        }
        finally
        {
            currentFile?.Dispose();
        }
    }

    private string ExecuteMockShell(string cmd)
    {
        if (CustomShellHandler is not null)
        {
            return CustomShellHandler(cmd);
        }

        if (string.Equals(cmd, "0 getduid", StringComparison.Ordinal))
        {
            if (Interlocked.Decrement(ref _emptyGetDuidRemaining) >= 0)
            {
                return "\n";
            }

            return FallbackDuid + "\n";
        }

        if (string.Equals(cmd, "0 vd_applist", StringComparison.Ordinal))
        {
            return AppListOutput;
        }

        if (string.Equals(cmd, "/usr/bin/pkgcmd -l", StringComparison.Ordinal))
        {
            return PkgCmdListOutput;
        }

        if (cmd.StartsWith("0 vd_appinstall ", StringComparison.Ordinal))
        {
            return RejectVdAppInstall ? "unknown command: vd_appinstall\n" : InstallOutput;
        }

        if (cmd.StartsWith("/usr/bin/pkgcmd -i ", StringComparison.Ordinal))
        {
            return InstallOutput;
        }

        if (cmd.StartsWith("0 vd_appuninstall ", StringComparison.Ordinal))
        {
            return RejectVdAppUninstall ? "unknown command: vd_appuninstall\n" : UninstallOutput;
        }

        if (cmd.StartsWith("/usr/bin/pkgcmd -u ", StringComparison.Ordinal))
        {
            return UninstallOutput;
        }

        if (cmd.StartsWith("0 execute ", StringComparison.Ordinal))
        {
            return LaunchOutput;
        }

        if (cmd.StartsWith("0 rmfile ", StringComparison.Ordinal))
        {
            if (RejectRmFile)
            {
                return "unknown command: rmfile\n";
            }

            string path = cmd.Substring("0 rmfile ".Length).Trim();
            RemovedFiles.Enqueue(path);
            return "rmfile ok\n";
        }

        if (cmd.StartsWith("/bin/rm -f ", StringComparison.Ordinal))
        {
            string path = cmd.Substring("/bin/rm -f ".Length).Trim().Trim('"');
            RemovedFiles.Enqueue(path);
            return string.Empty;
        }

        return "unknown command\n";
    }

    private bool ConsumeTransientConnectDrop()
    {
        while (true)
        {
            int cur = Volatile.Read(ref _remainingConnectDrops);
            if (cur <= 0)
            {
                return false;
            }

            if (Interlocked.CompareExchange(ref _remainingConnectDrops, cur - 1, cur) == cur)
            {
                return true;
            }
        }
    }

    private async Task<bool> HandleMockAuthAsync(NetworkStream stream, CancellationToken ct)
    {
        if (AuthMode == MockSdbAuthMode.MalformedTokenLength)
        {
            await SdbProtocol.WriteMessageAsync(
                stream,
                new SdbMessage(SdbCommand.AUTH, SdbProtocol.AuthToken, 0, new byte[] { 1, 2, 3, 4 }),
                ct).ConfigureAwait(false);
            return false;
        }

        byte[] token = RandomNumberGenerator.GetBytes(SdbProtocol.AuthTokenLength);
        await SdbProtocol.WriteMessageAsync(
            stream,
            new SdbMessage(SdbCommand.AUTH, SdbProtocol.AuthToken, 0, token),
            ct).ConfigureAwait(false);

        for (int round = 0; round < 5; round++)
        {
            SdbMessage? reply = await SdbProtocol.ReadMessageAsync(stream, ct).ConfigureAwait(false);
            if (reply is null || reply.Command != SdbCommand.AUTH)
            {
                return false;
            }

            ObservedAuthCommands.Enqueue(reply.Arg0);

            if (AuthMode == MockSdbAuthMode.RejectAll)
            {
                byte[] nextToken = RandomNumberGenerator.GetBytes(SdbProtocol.AuthTokenLength);
                await SdbProtocol.WriteMessageAsync(
                    stream,
                    new SdbMessage(SdbCommand.AUTH, SdbProtocol.AuthToken, 0, nextToken),
                    ct).ConfigureAwait(false);
                continue;
            }

            if (reply.Arg0 == SdbProtocol.AuthSignature)
            {
                if (VerifySignatureAgainstAuthorizedKeys(token, reply.Payload))
                {
                    return true;
                }

                // Unknown key: issue another AUTH_TOKEN so the client can offer AUTH_RSAPUBLICKEY.
                token = RandomNumberGenerator.GetBytes(SdbProtocol.AuthTokenLength);
                await SdbProtocol.WriteMessageAsync(
                    stream,
                    new SdbMessage(SdbCommand.AUTH, SdbProtocol.AuthToken, 0, token),
                    ct).ConfigureAwait(false);
                continue;
            }

            if (reply.Arg0 == SdbProtocol.AuthRsaPublicKey)
            {
                if (AuthMode != MockSdbAuthMode.RequirePublicKeyEnrollment)
                {
                    return false;
                }

                string text = reply.GetPayloadUtf8(trimNullTerminator: true);
                int space = text.IndexOf(' ');
                string b64 = space > 0 ? text.Substring(0, space) : text;
                if (!TryValidateAndroidPublicKeyStruct(b64, out _))
                {
                    return false;
                }

                AuthorizedPublicKeyBlobs[b64] = 1;
                return true;
            }

            return false;
        }

        return false;
    }

    private bool VerifySignatureAgainstAuthorizedKeys(byte[] token, byte[] signature)
    {
        foreach (string b64 in AuthorizedPublicKeyBlobs.Keys)
        {
            if (!TryValidateAndroidPublicKeyStruct(b64, out RSAParameters rsaParams))
            {
                continue;
            }

            using RSA rsa = RSA.Create();
            rsa.ImportParameters(rsaParams);
            if (rsa.VerifyHash(token, signature, HashAlgorithmName.SHA1, RSASignaturePadding.Pkcs1))
            {
                return true;
            }
        }

        return false;
    }

    public static bool TryValidateAndroidPublicKeyStruct(string base64Blob, out RSAParameters rsaParameters)
    {
        rsaParameters = default;
        byte[] raw;
        try
        {
            raw = Convert.FromBase64String(base64Blob);
        }
        catch (FormatException)
        {
            return false;
        }

        if (raw.Length != SdbAuthKey.PublicKeyStructBytes)
        {
            return false;
        }

        uint words = BinaryPrimitives.ReadUInt32LittleEndian(raw.AsSpan(0, 4));
        if (words != SdbAuthKey.ModulusWords)
        {
            return false;
        }

        uint n0inv = BinaryPrimitives.ReadUInt32LittleEndian(raw.AsSpan(4, 4));
        ReadOnlySpan<byte> nLe = raw.AsSpan(8, SdbAuthKey.ModulusBytes);
        ReadOnlySpan<byte> rrLe = raw.AsSpan(8 + SdbAuthKey.ModulusBytes, SdbAuthKey.ModulusBytes);
        uint exponent = BinaryPrimitives.ReadUInt32LittleEndian(raw.AsSpan(8 + (2 * SdbAuthKey.ModulusBytes), 4));

        uint n0 = BinaryPrimitives.ReadUInt32LittleEndian(nLe.Slice(0, 4));
        if (unchecked(n0inv * n0) != uint.MaxValue)
        {
            return false;
        }

        var modulus = new BigInteger(nLe, isUnsigned: true, isBigEndian: false);
        var actualRr = new BigInteger(rrLe, isUnsigned: true, isBigEndian: false);
        var expectedRr = BigInteger.ModPow(BigInteger.One << SdbAuthKey.KeySizeBits, 2, modulus);
        if (actualRr != expectedRr)
        {
            return false;
        }

        byte[] modulusBe = new byte[SdbAuthKey.ModulusBytes];
        if (!modulus.TryWriteBytes(modulusBe, out _, isUnsigned: true, isBigEndian: true))
        {
            return false;
        }

        byte[] expBeFull = new byte[4];
        BinaryPrimitives.WriteUInt32BigEndian(expBeFull, exponent);
        int firstNonZero = 0;
        while (firstNonZero < expBeFull.Length - 1 && expBeFull[firstNonZero] == 0)
        {
            firstNonZero++;
        }

        byte[] expBe = expBeFull.AsSpan(firstNonZero).ToArray();
        rsaParameters = new RSAParameters
        {
            Modulus = modulusBe,
            Exponent = expBe
        };
        return true;
    }

    private void RecordMaxWrte(int length)
    {
        while (true)
        {
            int current = Volatile.Read(ref _maxObservedWrteBytes);
            if (length <= current)
            {
                return;
            }

            if (Interlocked.CompareExchange(ref _maxObservedWrteBytes, length, current) == current)
            {
                return;
            }
        }
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        _cts.Cancel();
        try { _listener.Stop(); } catch { }
        try { _acceptLoop.Wait(TimeSpan.FromSeconds(2)); } catch { }
        try { Task.WhenAll(_clientTasks).Wait(TimeSpan.FromSeconds(2)); } catch { }
        _cts.Dispose();
    }

    public ValueTask DisposeAsync()
    {
        Dispose();
        return ValueTask.CompletedTask;
    }
}
