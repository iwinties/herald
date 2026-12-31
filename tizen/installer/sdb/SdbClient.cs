using System.Buffers.Binary;
using System.Globalization;
using System.Net.Sockets;
using System.Text;
using System.Text.RegularExpressions;

namespace Herald.TizenInstaller.Sdb;

/// <summary>
/// Exception raised for SDB transport, handshake, stream, or remote execution failures.
/// Inherits <see cref="IOException"/> so standard I/O handlers catch it cleanly.
/// </summary>
public sealed class SdbException : IOException
{
    public bool StreamRefused { get; }

    public SdbException(string message, bool streamRefused = false, Exception? innerException = null)
        : base(message, innerException)
    {
        StreamRefused = streamRefused;
    }
}

/// <summary>
/// Parsed response from the SDB <c>capability</c> service.
/// </summary>
public sealed record SdbCapabilities(
    string? Duid,
    string? PlatformVersion,
    string? ModelName,
    string? CpuArch,
    string? SdkToolPath,
    string? SdbdVersion,
    string? ProfileName,
    IReadOnlyDictionary<string, string> Raw)
{
    public static SdbCapabilities Parse(string rawText)
    {
        var map = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        if (!string.IsNullOrEmpty(rawText))
        {
            string[] lines = rawText.Split(new[] { '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries);
            foreach (string rawLine in lines)
            {
                string line = rawLine.Trim();
                if (line.Length == 0)
                {
                    continue;
                }

                int colon = line.IndexOf(':');
                if (colon <= 0)
                {
                    continue;
                }

                string key = line.Substring(0, colon);
                int lastControl = -1;
                for (int i = 0; i < key.Length; i++)
                {
                    if (key[i] < 0x20 || key[i] == 0x7F)
                    {
                        lastControl = i;
                    }
                }
                if (lastControl >= 0)
                {
                    key = key.Substring(lastControl + 1);
                }
                key = key.Trim();
                string value = line.Substring(colon + 1).Trim();
                if (key.Length > 0)
                {
                    map[key] = value;
                }
            }
        }

        string? Get(string key) =>
            map.TryGetValue(key, out string? v) && !string.IsNullOrWhiteSpace(v) ? v : null;

        return new SdbCapabilities(
            Duid: Get("duid"),
            PlatformVersion: Get("platform_version"),
            ModelName: Get("model_name"),
            CpuArch: Get("cpu_arch"),
            SdkToolPath: Get("sdk_toolpath"),
            SdbdVersion: Get("sdbd_version"),
            ProfileName: Get("profile_name"),
            Raw: map);
    }
}

/// <summary>
/// Represents an application installed on a Samsung Tizen TV as reported by <c>vd_applist</c> or <c>pkgcmd -l</c>.
/// </summary>
public sealed record SdbInstalledApp(string Name, string AppId, string PkgId);

/// <summary>
/// Structured outcome of an SDB package install or uninstall command.
/// </summary>
public sealed record SdbInstallResult(
    bool Success,
    string? ErrorCode,
    string ErrorCategory,
    string UserGuidance,
    string RawOutput);

/// <summary>
/// Maps Samsung Tizen SDB (<c>vd_appinstall</c> / <c>pkgcmd</c>) install and uninstall outputs
/// into structured results and actionable user guidance.
/// </summary>
public static class SdbErrorCatalog
{
    public const string CategoryNone = "None";
    public const string CategoryCertificateOrAccountMismatch = "CertificateOrAccountMismatch";
    public const string CategoryUnsupportedTizenVersion = "UnsupportedTizenVersion";
    public const string CategoryAuthorCertificateMismatch = "AuthorCertificateMismatch";
    public const string CategoryInvalidSignature = "InvalidSignature";
    public const string CategoryUnknownError = "UnknownError";

    private static readonly Regex BracketErrorRegex = new(
        @"\[\s*(\d+)\s*,\s*(-\d+)\s*\]",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    private static readonly Regex Code11822Regex = new(
        @"\[\s*118\s*,\s*-22\s*\]|\b118022\b",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static readonly Regex Code11819Regex = new(
        @"\[\s*118\s*,\s*-19\s*\]|\b118019\b",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static readonly Regex Code11811Regex = new(
        @"\[\s*118\s*,\s*-11\s*\]|\b118011\b",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static readonly Regex Code11812Regex = new(
        @"\[\s*118\s*,\s*-12\s*\]|\b118012\b",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static readonly Regex Text11822Regex = new(
        @"author certificate not match|author certificate.*mismatch",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static readonly Regex Text11819Regex = new(
        @"api[\s-]*version.*(higher|greater|unsupported)|required[\s-]*version",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static readonly Regex Text11811Regex = new(
        @"invalid signature|signature verification failed",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static readonly Regex Text11812Regex = new(
        @"check certificate error|non[\s-]*trusted certificate|invalid format of certificate in signature",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static readonly Regex ExplicitErrorWordRegex = new(
        @"\b(error|failed|fail)\b",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    public static SdbInstallResult ParseInstallOutput(string? rawOutput)
    {
        string text = rawOutput ?? string.Empty;

        // 1. Prioritize explicit numeric Samsung Tizen error codes over generic text phrases.
        if (Code11822Regex.IsMatch(text))
        {
            return BuildAuthorMismatchResult(text);
        }

        if (Code11819Regex.IsMatch(text))
        {
            return BuildUnsupportedVersionResult(text);
        }

        if (Code11811Regex.IsMatch(text))
        {
            return BuildInvalidSignatureResult(text);
        }

        if (Code11812Regex.IsMatch(text))
        {
            return BuildCertificateMismatchResult(text);
        }

        // Any other explicit negative bracket error code (e.g., [118, -99]) is an unambiguous failure,
        // even if an earlier status line emitted val[ok].
        Match negativeBracketMatch = BracketErrorRegex.Match(text);
        if (negativeBracketMatch.Success)
        {
            string code = $"[{negativeBracketMatch.Groups[1].Value}, {negativeBracketMatch.Groups[2].Value}]";
            return new SdbInstallResult(
                Success: false,
                ErrorCode: code,
                ErrorCategory: CategoryUnknownError,
                UserGuidance: $"Package installation failed with TV error {code}. Inspect the raw SDB output for details.",
                RawOutput: text);
        }

        // 2. Text-only classification when no numeric bracket error code was emitted.
        if (Text11822Regex.IsMatch(text))
        {
            return BuildAuthorMismatchResult(text);
        }

        if (Text11819Regex.IsMatch(text))
        {
            return BuildUnsupportedVersionResult(text);
        }

        if (Text11811Regex.IsMatch(text))
        {
            return BuildInvalidSignatureResult(text);
        }

        if (Text11812Regex.IsMatch(text))
        {
            return BuildCertificateMismatchResult(text);
        }

        // 3. Explicit failure markers override any earlier val[ok] / progress lines.
        bool hasExplicitFailure =
            text.Contains("val[fail]", StringComparison.OrdinalIgnoreCase) ||
            text.Contains("WAS_FALSE", StringComparison.OrdinalIgnoreCase) ||
            text.Contains("install failed", StringComparison.OrdinalIgnoreCase) ||
            text.Contains("processing result : fail", StringComparison.OrdinalIgnoreCase) ||
            ExplicitErrorWordRegex.IsMatch(text);

        if (!hasExplicitFailure && IsInstallSuccess(text))
        {
            return new SdbInstallResult(
                Success: true,
                ErrorCode: null,
                ErrorCategory: CategoryNone,
                UserGuidance: "Package installed successfully.",
                RawOutput: text);
        }

        return new SdbInstallResult(
            Success: false,
            ErrorCode: "unknown",
            ErrorCategory: CategoryUnknownError,
            UserGuidance: "Package installation failed or returned an unrecognized response. Inspect the raw SDB output for details.",
            RawOutput: text);
    }

    private static SdbInstallResult BuildCertificateMismatchResult(string text) => new(
        Success: false,
        ErrorCode: "[118, -12]",
        ErrorCategory: CategoryCertificateOrAccountMismatch,
        UserGuidance: "Samsung TV rejected the distributor certificate ([118, -12] / 118012). " +
                      "Ensure your Samsung certificate profile includes this TV's exact DUID, " +
                      "was minted with a valid Samsung Account, has not expired, " +
                      "the TV's date and time are set accurately (a TV clock reset to 1970 causes certificate rejection), " +
                      "and (on Tizen 4.0 and older TVs) " +
                      "includes a matching device-profile.xml pushed to the TV's sdk_tools directory, then retry.",
        RawOutput: text);

    private static SdbInstallResult BuildUnsupportedVersionResult(string text) => new(
        Success: false,
        ErrorCode: "[118, -19]",
        ErrorCategory: CategoryUnsupportedTizenVersion,
        UserGuidance: "Samsung TV rejected the package because the TV's Tizen OS version is older than the " +
                      "package's required api-version ([118, -19] / 118019). Check TV Settings -> Support -> " +
                      "Software Update for newer firmware or use a package targeting this TV's Tizen version.",
        RawOutput: text);

    private static SdbInstallResult BuildAuthorMismatchResult(string text) => new(
        Success: false,
        ErrorCode: "[118, -22]",
        ErrorCategory: CategoryAuthorCertificateMismatch,
        UserGuidance: "An existing copy of this app on the TV was signed with a different Author certificate " +
                      "([118, -22]). Uninstall the existing app from the TV first (or enable reinstall on " +
                      "author mismatch) and retry installation.",
        RawOutput: text);

    private static SdbInstallResult BuildInvalidSignatureResult(string text) => new(
        Success: false,
        ErrorCode: "[118, -11]",
        ErrorCategory: CategoryInvalidSignature,
        UserGuidance: "Samsung TV rejected the package's XMLDSIG signature as invalid or corrupted ([118, -11]). " +
                      "Re-sign the unsigned package with a valid Author and Distributor certificate profile and retry.",
        RawOutput: text);

    public static SdbInstallResult ParseUninstallOutput(string? rawOutput)
    {
        string text = rawOutput ?? string.Empty;

        bool hasExplicitFailure =
            text.Contains("val[fail]", StringComparison.OrdinalIgnoreCase) ||
            text.Contains("WAS_FALSE", StringComparison.OrdinalIgnoreCase) ||
            text.Contains("uninstall failed", StringComparison.OrdinalIgnoreCase) ||
            text.Contains("not installed", StringComparison.OrdinalIgnoreCase) ||
            text.Contains("error", StringComparison.OrdinalIgnoreCase);

        bool hasSuccess =
            text.Contains("uninstall completed", StringComparison.OrdinalIgnoreCase) ||
            text.Contains("val[ok]", StringComparison.OrdinalIgnoreCase) ||
            text.Contains("was_uninstall_app return WAS_TRUE", StringComparison.OrdinalIgnoreCase) ||
            text.Contains("uninstalled", StringComparison.OrdinalIgnoreCase);

        if (!hasExplicitFailure && hasSuccess)
        {
            return new SdbInstallResult(
                Success: true,
                ErrorCode: null,
                ErrorCategory: CategoryNone,
                UserGuidance: "Package uninstalled successfully.",
                RawOutput: text);
        }

        Match bracketMatch = BracketErrorRegex.Match(text);
        string? detectedCode = bracketMatch.Success
            ? $"[{bracketMatch.Groups[1].Value}, {bracketMatch.Groups[2].Value}]"
            : null;

        return new SdbInstallResult(
            Success: false,
            ErrorCode: detectedCode ?? "unknown",
            ErrorCategory: CategoryUnknownError,
            UserGuidance: "Package uninstall failed. Confirm the package ID is currently installed on the TV.",
            RawOutput: text);
    }

    private static bool IsInstallSuccess(string text)
    {
        return text.Contains("install completed", StringComparison.OrdinalIgnoreCase) ||
               text.Contains("val[ok]", StringComparison.OrdinalIgnoreCase) ||
               text.Contains("was_install_app return WAS_TRUE", StringComparison.OrdinalIgnoreCase);
    }
}

/// <summary>
/// Full-duplex multiplexed stream over an established <see cref="SdbClient"/> connection.
/// </summary>
public sealed class SdbStream : IAsyncDisposable
{
    private readonly SdbClient _client;
    private readonly Queue<byte[]> _incomingChunks = new();
    private bool _remoteClosed;
    private bool _localClosed;
    private bool _disposed;

    internal SdbStream(SdbClient client, uint localId, uint remoteId)
    {
        _client = client;
        LocalId = localId;
        RemoteId = remoteId;
    }

    public uint LocalId { get; }
    public uint RemoteId { get; }
    public bool IsClosed => _remoteClosed || _localClosed || _disposed;

    /// <summary>
    /// Writes payload bytes to the stream, splitting into <c>WRTE</c> frames respecting negotiated <c>MaxData</c>
    /// and waiting for peer <c>OKAY</c> after each frame while buffering any interleaved incoming <c>WRTE</c> data.
    /// </summary>
    public async Task WriteAsync(ReadOnlyMemory<byte> data, CancellationToken cancellationToken = default)
    {
        ThrowIfDisposed();
        if (_remoteClosed || _localClosed)
        {
            throw new SdbException("Cannot write to a closed SDB stream.");
        }

        int maxFrame = _client.NegotiatedMaxData;
        int offset = 0;
        while (offset < data.Length)
        {
            int chunkLen = Math.Min(maxFrame, data.Length - offset);
            byte[] payload = data.Slice(offset, chunkLen).ToArray();
            await _client.WriteWireMessageAsync(
                new SdbMessage(SdbCommand.WRTE, LocalId, RemoteId, payload),
                cancellationToken).ConfigureAwait(false);

            bool acked = false;
            while (!acked)
            {
                SdbMessage? incoming = await _client.ReadWireMessageAsync(cancellationToken).ConfigureAwait(false);
                if (incoming is null)
                {
                    _remoteClosed = true;
                    throw new EndOfStreamException("SDB connection closed while waiting for WRTE OKAY.");
                }

                if (incoming.Arg1 != LocalId)
                {
                    // Drain stray control messages belonging to previously closed streams.
                    continue;
                }

                switch (incoming.Command)
                {
                    case SdbCommand.OKAY when incoming.Arg0 == RemoteId:
                        acked = true;
                        break;

                    case SdbCommand.WRTE when incoming.Arg0 == RemoteId:
                        if (incoming.Payload.Length > 0)
                        {
                            _incomingChunks.Enqueue(incoming.Payload);
                        }

                        await _client.WriteWireMessageAsync(
                            new SdbMessage(SdbCommand.OKAY, LocalId, RemoteId),
                            cancellationToken).ConfigureAwait(false);
                        break;

                    case SdbCommand.CLSE:
                        _remoteClosed = true;
                        await SendLocalCloseIfNeededAsync(cancellationToken).ConfigureAwait(false);
                        throw new SdbException("Remote SDB stream closed during write.");

                    default:
                        break;
                }
            }

            offset += chunkLen;
        }
    }

    /// <summary>
    /// Reads the next incoming <c>WRTE</c> payload chunk, or returns <see langword="null"/> when the remote closes the stream.
    /// </summary>
    public async Task<byte[]?> ReadChunkAsync(CancellationToken cancellationToken = default)
    {
        ThrowIfDisposed();
        if (_incomingChunks.Count > 0)
        {
            return _incomingChunks.Dequeue();
        }

        if (_remoteClosed)
        {
            return null;
        }

        while (true)
        {
            SdbMessage? incoming = await _client.ReadWireMessageAsync(cancellationToken).ConfigureAwait(false);
            if (incoming is null)
            {
                _remoteClosed = true;
                return null;
            }

            if (incoming.Arg1 != LocalId)
            {
                continue;
            }

            switch (incoming.Command)
            {
                case SdbCommand.WRTE when incoming.Arg0 == RemoteId:
                    await _client.WriteWireMessageAsync(
                        new SdbMessage(SdbCommand.OKAY, LocalId, RemoteId),
                        cancellationToken).ConfigureAwait(false);
                    return incoming.Payload;

                case SdbCommand.CLSE:
                    _remoteClosed = true;
                    await SendLocalCloseIfNeededAsync(cancellationToken).ConfigureAwait(false);
                    return null;

                case SdbCommand.OKAY:
                    continue;

                default:
                    continue;
            }
        }
    }

    /// <summary>
    /// Reads exactly <paramref name="count"/> bytes across one or more <c>WRTE</c> frames.
    /// </summary>
    public async Task<byte[]> ReadExactAsync(int count, CancellationToken cancellationToken = default)
    {
        if (count < 0)
        {
            throw new ArgumentOutOfRangeException(nameof(count));
        }

        if (count == 0)
        {
            return Array.Empty<byte>();
        }

        byte[] result = new byte[count];
        int filled = 0;

        while (filled < count)
        {
            byte[]? chunk = await ReadChunkAsync(cancellationToken).ConfigureAwait(false);
            if (chunk is null)
            {
                throw new EndOfStreamException(
                    $"SDB stream closed before receiving requested {count} bytes ({filled} received).");
            }

            if (chunk.Length == 0)
            {
                continue;
            }

            int needed = count - filled;
            if (chunk.Length <= needed)
            {
                Buffer.BlockCopy(chunk, 0, result, filled, chunk.Length);
                filled += chunk.Length;
            }
            else
            {
                Buffer.BlockCopy(chunk, 0, result, filled, needed);
                filled += needed;
                byte[] remainder = new byte[chunk.Length - needed];
                Buffer.BlockCopy(chunk, needed, remainder, 0, remainder.Length);
                // Re-insert remainder at front of queue.
                var existing = _incomingChunks.ToArray();
                _incomingChunks.Clear();
                _incomingChunks.Enqueue(remainder);
                foreach (byte[] item in existing)
                {
                    _incomingChunks.Enqueue(item);
                }
            }
        }

        return result;
    }

    /// <summary>
    /// Reads the entire stream as UTF-8 text until remote <c>CLSE</c>, optionally streaming completed lines to <paramref name="onLine"/>.
    /// </summary>
    public async Task<string> ReadAllUtf8Async(
        Action<string>? onLine = null,
        int maxBytes = 4 * 1024 * 1024,
        CancellationToken cancellationToken = default)
    {
        var fullOutput = new StringBuilder();
        var pendingLine = new StringBuilder();
        Decoder decoder = Encoding.UTF8.GetDecoder();
        int totalBytes = 0;
        char[] charBuf = new char[4096];

        while (true)
        {
            byte[]? chunk = await ReadChunkAsync(cancellationToken).ConfigureAwait(false);
            if (chunk is null)
            {
                break;
            }

            totalBytes += chunk.Length;
            if (totalBytes > maxBytes)
            {
                throw new InvalidDataException($"SDB stream output exceeded safety cap of {maxBytes} bytes.");
            }

            int byteIndex = 0;
            while (byteIndex < chunk.Length)
            {
                decoder.Convert(
                    chunk,
                    byteIndex,
                    chunk.Length - byteIndex,
                    charBuf,
                    0,
                    charBuf.Length,
                    flush: false,
                    out int bytesUsed,
                    out int charsUsed,
                    out _);
                byteIndex += bytesUsed;
                AppendAndEmitLines(charBuf, charsUsed, fullOutput, pendingLine, onLine);
            }
        }

        // Flush decoder state at EOF.
        decoder.Convert(Array.Empty<byte>(), 0, 0, charBuf, 0, charBuf.Length, flush: true, out _, out int finalChars, out _);
        if (finalChars > 0)
        {
            AppendAndEmitLines(charBuf, finalChars, fullOutput, pendingLine, onLine);
        }

        if (onLine is not null && pendingLine.Length > 0)
        {
            string tail = pendingLine.ToString().TrimEnd('\r');
            onLine(tail);
        }

        return fullOutput.ToString();
    }

    private static void AppendAndEmitLines(
        char[] chars,
        int count,
        StringBuilder fullOutput,
        StringBuilder pendingLine,
        Action<string>? onLine)
    {
        if (count <= 0)
        {
            return;
        }

        fullOutput.Append(chars, 0, count);
        if (onLine is null)
        {
            return;
        }

        for (int i = 0; i < count; i++)
        {
            char c = chars[i];
            if (c == '\n')
            {
                string line = pendingLine.ToString().TrimEnd('\r');
                pendingLine.Clear();
                onLine(line);
            }
            else
            {
                pendingLine.Append(c);
            }
        }
    }

    private async Task SendLocalCloseIfNeededAsync(CancellationToken cancellationToken)
    {
        if (_localClosed)
        {
            return;
        }

        _localClosed = true;
        try
        {
            await _client.WriteWireMessageAsync(
                new SdbMessage(SdbCommand.CLSE, LocalId, RemoteId),
                cancellationToken).ConfigureAwait(false);
        }
        catch (Exception)
        {
            // Best-effort close on teardown.
        }
    }

    private void ThrowIfDisposed()
    {
        if (_disposed)
        {
            throw new ObjectDisposedException(nameof(SdbStream));
        }
    }

    public async ValueTask DisposeAsync()
    {
        if (_disposed)
        {
            return;
        }

        try
        {
            if (!_localClosed && _client.IsConnected)
            {
                using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(2));
                await SendLocalCloseIfNeededAsync(cts.Token).ConfigureAwait(false);
            }
        }
        finally
        {
            _disposed = true;
            _client.ReleaseStreamGate();
        }
    }
}

/// <summary>
/// Pure-C# in-process Smart Development Bridge (SDB) TCP client for Samsung Tizen TVs (<c>TCP :26101</c>).
/// </summary>
public sealed class SdbClient : IAsyncDisposable, IDisposable
{
    public const int DefaultPort = 26101;
    public const long MaxPushFileBytes = 134_217_728; // 128 MiB
    public const int SyncDataMaxChunkBytes = 65536;
    public const int DefaultUnixFileMode = 0x81A4; // S_IFREG | 0644 (33188, POSIX regular file)
    public const int DefaultConnectAttempts = 3;
    public const int MaxConnectAttempts = 5;
    public static readonly TimeSpan DefaultConnectRetryDelay = TimeSpan.FromMilliseconds(400);

    private static readonly Regex SafeIdentifierRegex = new(
        @"^[A-Za-z0-9._-]{1,128}$",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    private static readonly Regex SafeRemotePathRegex = new(
        @"^[A-Za-z0-9._/@+-]{1,512}$",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    private static readonly Regex VdAppTitleRegex = new(
        @"app_title\s*=\s*'([^']*)'(?:\s+.*?(?:app_tizen_id|app_id)\s*=\s*'([^']+)')?(?:\s+.*?(?:pkg_id|package_id)\s*=\s*'([^']+)')?",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static readonly Regex QuotedAppPairRegex = new(
        @"^\s*'([^']*)'\s+'([^']+)'(?:\s+'([^']+)')?\s*$",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    private static readonly Regex PkgCmdLineRegex = new(
        @"pkgid\s*\[([^\]]+)\]",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static readonly Regex PkgCmdNameRegex = new(
        @"name\s*\[([^\]]*)\]",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static readonly Regex PkgCmdAppIdRegex = new(
        @"app_?id\s*\[([^\]]+)\]",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static readonly Regex TizenTenCharPrefixRegex = new(
        @"^([A-Za-z0-9]{10})\.",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    private static readonly Regex PidExplicitRegex = new(
        @"\bpid\s*(?:\[\s*(\d{1,9})\s*\]|[:=]\s*(\d{1,9})(?=\s|\)|,|;|$))",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static readonly Regex PidBareLineRegex = new(
        @"^\s*(\d{1,9})\s*$",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    private static readonly Regex LaunchFailureRegex = new(
        @"\b(?:not|no|never|unsuccessful(?:ly)?|unable|cannot|can't|couldn't|wasn't|isn't|didn't|doesn't|won't|fail(?:ed|ure|ing|s)?|error(?:s)?|denied|invalid|refused|unknown|missing|abort(?:ed)?|exception)\b|val\s*\[\s*(?:fail|err|false|no|ng)\b",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static readonly Regex LaunchBracketPairStatusRegex = new(
        @"\[\s*([+-]?\d+)\s*,\s*([+-]?\d+)\s*\]",
        RegexOptions.Compiled | RegexOptions.CultureInvariant);

    private static readonly Regex LaunchCmdRetStatusRegex = new(
        @"\bcmd_ret\s*[:=]\s*([+-]?\d+)\b",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static readonly Regex LaunchReturnCodeStatusRegex = new(
        @"\b(?:ret|rc|err(?:or)?_?code)\s*[:=]\s*([+-]?\d+)\b",
        RegexOptions.Compiled | RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private readonly SemaphoreSlim _streamGate = new(1, 1);
    private readonly Func<SdbAuthKey>? _authKeyProvider;
    private readonly int _connectAttempts;
    private readonly TimeSpan _connectRetryDelay;
    private TcpClient? _tcp;
    private NetworkStream? _networkStream;
    private uint _nextLocalId;
    private bool _disposed;

    public SdbClient(
        string host,
        int port = DefaultPort,
        TimeSpan? controlTimeout = null,
        TimeSpan? installTimeout = null,
        Func<SdbAuthKey>? authKeyProvider = null,
        int connectAttempts = DefaultConnectAttempts,
        TimeSpan? connectRetryDelay = null)
    {
        if (string.IsNullOrWhiteSpace(host))
        {
            throw new ArgumentException("Host must not be empty.", nameof(host));
        }

        if (port is < 1 or > 65535)
        {
            throw new ArgumentOutOfRangeException(nameof(port), "Port must be between 1 and 65535.");
        }

        if (connectAttempts is < 1 or > MaxConnectAttempts)
        {
            throw new ArgumentOutOfRangeException(
                nameof(connectAttempts),
                $"Connect attempts must be between 1 and {MaxConnectAttempts}.");
        }

        TimeSpan effectiveRetryDelay = connectRetryDelay ?? DefaultConnectRetryDelay;
        if (effectiveRetryDelay < TimeSpan.Zero || effectiveRetryDelay > TimeSpan.FromSeconds(2))
        {
            throw new ArgumentOutOfRangeException(
                nameof(connectRetryDelay),
                "Connect retry delay must be between 0 and 2 seconds.");
        }

        Host = host.Trim();
        Port = port;
        ControlTimeout = controlTimeout ?? TimeSpan.FromSeconds(10);
        InstallTimeout = installTimeout ?? TimeSpan.FromSeconds(120);
        NegotiatedMaxData = SdbProtocol.MaxData;
        _authKeyProvider = authKeyProvider;
        _connectAttempts = connectAttempts;
        _connectRetryDelay = effectiveRetryDelay;
    }

    public string Host { get; }
    public int Port { get; }
    public TimeSpan ControlTimeout { get; }
    public TimeSpan InstallTimeout { get; }
    public int NegotiatedMaxData { get; private set; }
    public string? RemoteBanner { get; private set; }
    public bool IsConnected => !_disposed && _tcp is { Connected: true } && _networkStream is not null;

    /// <summary>
    /// Validates a Tizen package ID or app ID (<c>^[A-Za-z0-9._-]+$</c>).
    /// </summary>
    public static void ValidateIdentifier(string value, string paramName)
    {
        if (string.IsNullOrWhiteSpace(value) ||
            value.StartsWith("-", StringComparison.Ordinal) ||
            value.Contains("..", StringComparison.Ordinal) ||
            !SafeIdentifierRegex.IsMatch(value))
        {
            throw new ArgumentException(
                $"Invalid {paramName} '{value}': must match ^[A-Za-z0-9._-]+$ (1-128 chars, no leading '-' or '..').",
                paramName);
        }
    }

    /// <summary>
    /// Validates a remote file path on the TV, rejecting traversal (<c>..</c>) and all shell metacharacters.
    /// </summary>
    public static void ValidateRemotePath(string remotePath, string paramName = "remotePath")
    {
        if (string.IsNullOrWhiteSpace(remotePath))
        {
            throw new ArgumentException("Remote path must not be empty.", paramName);
        }

        if (remotePath.Contains("..", StringComparison.Ordinal) ||
            remotePath.StartsWith("-", StringComparison.Ordinal) ||
            !SafeRemotePathRegex.IsMatch(remotePath))
        {
            throw new ArgumentException(
                $"Invalid remote path '{remotePath}': must not contain '..' or shell metacharacters.",
                paramName);
        }
    }

    /// <summary>
    /// Validates the package extension is strictly <c>"tpk"</c> or <c>"wgt"</c>.
    /// </summary>
    public static void ValidatePackageExtension(string packageExt, string paramName = "packageExt")
    {
        if (!string.Equals(packageExt, "tpk", StringComparison.Ordinal) &&
            !string.Equals(packageExt, "wgt", StringComparison.Ordinal))
        {
            throw new ArgumentException(
                $"Invalid package extension '{packageExt}': must be strictly \"tpk\" or \"wgt\".",
                paramName);
        }
    }

    private sealed class TransientConnectDropException : Exception
    {
        public TransientConnectDropException(SdbException sdbException)
            : base(sdbException.Message, sdbException)
        {
            SdbException = sdbException;
        }

        public SdbException SdbException { get; }
    }

    /// <summary>
    /// Connects over TCP to the TV's SDB daemon and completes the <c>CNXN</c> (and optional RSA <c>AUTH</c>) handshake.
    /// Retries transient mid-handshake drops within the single <see cref="ControlTimeout"/> budget.
    /// </summary>
    public async Task ConnectAsync(CancellationToken cancellationToken = default)
    {
        ThrowIfDisposed();
        if (IsConnected)
        {
            return;
        }

        using CancellationTokenSource timeoutCts = CreateLinkedTimeout(ControlTimeout, cancellationToken);
        for (int attempt = 1; attempt <= _connectAttempts; attempt++)
        {
            try
            {
                await ConnectOnceAsync(timeoutCts.Token, cancellationToken).ConfigureAwait(false);
                return;
            }
            catch (TransientConnectDropException ex)
            {
                if (attempt >= _connectAttempts || timeoutCts.IsCancellationRequested)
                {
                    throw ex.SdbException;
                }

                if (_connectRetryDelay > TimeSpan.Zero)
                {
                    try
                    {
                        await Task.Delay(_connectRetryDelay, timeoutCts.Token).ConfigureAwait(false);
                    }
                    catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested)
                    {
                        throw ex.SdbException;
                    }
                }
            }
        }
    }

    private async Task ConnectOnceAsync(CancellationToken timeoutToken, CancellationToken callerToken)
    {
        var tcp = new TcpClient { NoDelay = true };

        try
        {
            try
            {
                await tcp.ConnectAsync(Host, Port, timeoutToken).ConfigureAwait(false);
            }
            catch (SocketException ex) when (ex.SocketErrorCode == SocketError.ConnectionRefused)
            {
                throw new SdbException(
                    $"SDB connection refused at {Host}:{Port}. Ensure Developer Mode is ON on the Samsung TV, " +
                    "Host PC IP is set to this host's LAN IP, and the TV was fully rebooted (hold Power 5 s).",
                    innerException: ex);
            }
            catch (SocketException ex) when (IsTransientConnectSocketError(ex.SocketErrorCode))
            {
                throw new TransientConnectDropException(new SdbException(
                    $"TV at {Host}:{Port} reset the SDB connection during TCP connect. " +
                    "Verify Developer Mode is ON, Host PC IP matches this machine's LAN IP, and no other SDB client is connected.",
                    innerException: ex));
            }
            catch (OperationCanceledException ex) when (!callerToken.IsCancellationRequested)
            {
                throw new SdbException(
                    $"Timed out connecting to SDB at {Host}:{Port} after {ControlTimeout.TotalSeconds:0.#}s. " +
                    "Verify the TV is powered on, on the same LAN, and Developer Mode is enabled.",
                    innerException: ex);
            }

            NetworkStream stream = tcp.GetStream();
            byte[] cnxnPayload = Encoding.UTF8.GetBytes("host::\0");
            var cnxn = new SdbMessage(
                SdbCommand.CNXN,
                SdbProtocol.ProtocolVersion,
                (uint)SdbProtocol.MaxData,
                cnxnPayload);

            try
            {
                await SdbProtocol.WriteMessageAsync(stream, cnxn, timeoutToken).ConfigureAwait(false);
            }
            catch (Exception ex) when (IsTransientHandshakeIoException(ex))
            {
                throw new TransientConnectDropException(new SdbException(
                    $"TV at {Host}:{Port} closed the SDB connection immediately during CNXN handshake. " +
                    "This usually means Developer Mode is OFF, Host PC IP on the TV does not match this machine's LAN IP, " +
                    "another SDB client is already connected, or the TV needs a full reboot.",
                    innerException: ex));
            }
            catch (OperationCanceledException ex) when (!callerToken.IsCancellationRequested)
            {
                throw new SdbException(
                    $"Timed out during SDB CNXN handshake with {Host}:{Port} after {ControlTimeout.TotalSeconds:0.#}s.",
                    innerException: ex);
            }

            SdbMessage? reply;
            try
            {
                reply = await SdbProtocol.ReadMessageAsync(stream, timeoutToken).ConfigureAwait(false);
            }
            catch (Exception ex) when (IsTransientHandshakeIoException(ex))
            {
                throw new TransientConnectDropException(new SdbException(
                    $"TV at {Host}:{Port} closed the SDB connection immediately during CNXN handshake. " +
                    "This usually means Developer Mode is OFF, Host PC IP on the TV does not match this machine's LAN IP, " +
                    "another SDB client is already connected, or the TV needs a full reboot.",
                    innerException: ex));
            }
            catch (OperationCanceledException ex) when (!callerToken.IsCancellationRequested)
            {
                throw new SdbException(
                    $"Timed out waiting for SDB CNXN response from {Host}:{Port} after {ControlTimeout.TotalSeconds:0.#}s.",
                    innerException: ex);
            }

            if (reply is null)
            {
                throw new TransientConnectDropException(new SdbException(
                    $"TV at {Host}:{Port} dropped the SDB connection immediately without sending CNXN. " +
                    "Verify Developer Mode is ON, Host PC IP on the TV matches this machine's LAN IP, " +
                    "and the TV was fully rebooted after saving Developer Mode settings."));
            }

            if (reply.Command == SdbCommand.AUTH)
            {
                reply = await HandleAuthHandshakeAsync(stream, reply, timeoutToken, callerToken).ConfigureAwait(false);
            }

            if (reply.Command != SdbCommand.CNXN)
            {
                throw new InvalidDataException(
                    $"Unexpected SDB handshake response {reply}; expected CNXN.");
            }

            int remoteMax = reply.Arg1 >= int.MaxValue ? SdbProtocol.MaxData : (int)reply.Arg1;
            NegotiatedMaxData = Math.Clamp(Math.Min(SdbProtocol.MaxData, remoteMax), SdbProtocol.MinMaxData, SdbProtocol.MaxData);
            RemoteBanner = reply.GetPayloadUtf8(trimNullTerminator: true);
            _tcp = tcp;
            _networkStream = stream;
            _nextLocalId = 0;
        }
        catch
        {
            tcp.Dispose();
            throw;
        }
    }

    private async Task<SdbMessage> HandleAuthHandshakeAsync(
        NetworkStream stream,
        SdbMessage initialAuth,
        CancellationToken timeoutToken,
        CancellationToken callerToken)
    {
        if (_authKeyProvider is null)
        {
            throw new SdbException(
                $"TV at {Host}:{Port} requested SDB RSA AUTH, but no SDB authentication key provider was configured.");
        }

        using SdbAuthKey authKey = _authKeyProvider()
            ?? throw new SdbException(
                $"TV at {Host}:{Port} requested SDB RSA AUTH, but the configured SDB authentication key provider returned null.");

        bool signatureSent = false;
        bool publicKeySent = false;
        int authRounds = 0;
        SdbMessage reply = initialAuth;

        while (reply.Command == SdbCommand.AUTH)
        {
            if (++authRounds > SdbProtocol.MaxAuthRounds)
            {
                throw new SdbException(
                    $"TV at {Host}:{Port} exceeded the maximum SDB RSA AUTH rounds ({SdbProtocol.MaxAuthRounds}). " +
                    "Check the TV screen for a debugging authorization prompt, approve it, and retry.");
            }

            if (reply.Arg0 != SdbProtocol.AuthToken)
            {
                throw new SdbException(
                    $"TV at {Host}:{Port} sent unexpected SDB AUTH subtype {reply.Arg0} (expected AUTH_TOKEN={SdbProtocol.AuthToken}). " +
                    "Check the TV screen for a debugging authorization prompt or verify Developer Mode settings.");
            }

            if (reply.Payload.Length != SdbProtocol.AuthTokenLength)
            {
                throw new InvalidDataException(
                    $"TV at {Host}:{Port} sent malformed SDB AUTH_TOKEN of {reply.Payload.Length} bytes (expected {SdbProtocol.AuthTokenLength}).");
            }

            SdbMessage outgoing;
            if (!signatureSent)
            {
                byte[] signature = authKey.SignToken(reply.Payload);
                outgoing = new SdbMessage(SdbCommand.AUTH, SdbProtocol.AuthSignature, 0, signature);
                signatureSent = true;
            }
            else if (!publicKeySent)
            {
                byte[] pubKeyPayload = authKey.EncodePublicKeyPayload();
                outgoing = new SdbMessage(SdbCommand.AUTH, SdbProtocol.AuthRsaPublicKey, 0, pubKeyPayload);
                publicKeySent = true;
            }
            else
            {
                throw new SdbException(
                    $"TV at {Host}:{Port} rejected SDB RSA AUTH signature and public key. " +
                    "Approve the debugging authorization prompt on the TV screen and retry.");
            }

            try
            {
                await SdbProtocol.WriteMessageAsync(stream, outgoing, timeoutToken).ConfigureAwait(false);
                SdbMessage? next = await SdbProtocol.ReadMessageAsync(stream, timeoutToken).ConfigureAwait(false);
                if (next is null)
                {
                    throw new SdbException(publicKeySent
                        ? $"TV at {Host}:{Port} closed the SDB connection after receiving the host RSA public key. " +
                          "Check the TV screen for a debugging authorization prompt, approve it, and retry."
                        : $"TV at {Host}:{Port} closed the SDB connection during RSA AUTH handshake. " +
                          "Verify Developer Mode is ON and approve any authorization prompt on the TV screen.");
                }

                reply = next;
            }
            catch (SdbException)
            {
                throw;
            }
            catch (OperationCanceledException ex) when (!callerToken.IsCancellationRequested)
            {
                throw new SdbException(publicKeySent
                    ? $"Timed out waiting for TV at {Host}:{Port} to accept the SDB RSA public key. " +
                      "Approve the debugging authorization prompt on the TV screen and retry."
                    : $"Timed out during SDB RSA AUTH handshake with {Host}:{Port}.",
                    innerException: ex);
            }
            catch (Exception ex) when (ex is EndOfStreamException or IOException or SocketException)
            {
                throw new SdbException(publicKeySent
                    ? $"TV at {Host}:{Port} disconnected while waiting for SDB RSA public key approval. " +
                      "Approve the debugging authorization prompt on the TV screen and retry."
                    : $"TV at {Host}:{Port} disconnected during SDB RSA AUTH handshake.",
                    innerException: ex);
            }
        }

        return reply;
    }

    private static bool IsTransientConnectSocketError(SocketError code) =>
        code is SocketError.ConnectionReset or SocketError.ConnectionAborted or SocketError.Shutdown;

    private static bool IsTransientHandshakeIoException(Exception ex)
    {
        if (ex is InvalidDataException)
        {
            return false;
        }

        if (ex is SocketException sockEx)
        {
            return IsTransientConnectSocketError(sockEx.SocketErrorCode);
        }

        if (ex is IOException && ex.InnerException is SocketException innerSock)
        {
            return IsTransientConnectSocketError(innerSock.SocketErrorCode);
        }

        return ex is EndOfStreamException or IOException;
    }

    /// <summary>
    /// Opens a logical SDB stream (<c>OPEN</c> -&gt; <c>OKAY</c>) for a service destination
    /// such as <c>"capability"</c>, <c>"sync:"</c>, or <c>"shell:..."</c>.
    /// </summary>
    public async Task<SdbStream> OpenStreamAsync(
        string destination,
        CancellationToken cancellationToken = default)
    {
        ThrowIfDisposed();
        EnsureConnected();

        if (string.IsNullOrEmpty(destination))
        {
            throw new ArgumentException("SDB stream destination must not be empty.", nameof(destination));
        }

        await _streamGate.WaitAsync(cancellationToken).ConfigureAwait(false);
        try
        {
            uint localId = unchecked(++_nextLocalId);
            if (localId == 0)
            {
                localId = ++_nextLocalId;
            }

            byte[] payload = Encoding.UTF8.GetBytes(destination + "\0");
            await WriteWireMessageAsync(new SdbMessage(SdbCommand.OPEN, localId, 0, payload), cancellationToken)
                .ConfigureAwait(false);

            while (true)
            {
                SdbMessage? reply = await ReadWireMessageAsync(cancellationToken).ConfigureAwait(false);
                if (reply is null)
                {
                    throw new EndOfStreamException(
                        $"SDB connection closed while opening stream '{destination}'.");
                }

                if (reply.Arg1 != localId)
                {
                    // Ignore delayed close/ack packets from previously closed streams.
                    continue;
                }

                if (reply.Command == SdbCommand.OKAY)
                {
                    return new SdbStream(this, localId, reply.Arg0);
                }

                if (reply.Command == SdbCommand.CLSE)
                {
                    throw new SdbException(
                        $"Remote SDB daemon refused stream '{destination}'.",
                        streamRefused: true);
                }
            }
        }
        catch
        {
            _streamGate.Release();
            throw;
        }
    }

    /// <summary>
    /// Queries the Samsung reference <c>capability:</c> service (falling back to legacy <c>capability</c>
    /// when refused) and parses device metadata (<c>duid</c>, <c>platform_version</c>, etc.).
    /// </summary>
    public async Task<SdbCapabilities> GetCapabilitiesAsync(CancellationToken cancellationToken = default)
    {
        using CancellationTokenSource timeoutCts = CreateLinkedTimeout(ControlTimeout, cancellationToken);
        string? text = null;
        try
        {
            await using SdbStream stream = await OpenStreamAsync("capability:", timeoutCts.Token).ConfigureAwait(false);
            text = await stream.ReadAllUtf8Async(maxBytes: 256 * 1024, cancellationToken: timeoutCts.Token)
                .ConfigureAwait(false);
        }
        catch (SdbException ex) when (ex.StreamRefused)
        {
            text = null;
        }

        if (string.IsNullOrWhiteSpace(text))
        {
            await using SdbStream fallbackStream = await OpenStreamAsync("capability", timeoutCts.Token).ConfigureAwait(false);
            text = await fallbackStream.ReadAllUtf8Async(maxBytes: 256 * 1024, cancellationToken: timeoutCts.Token)
                .ConfigureAwait(false);
        }

        return SdbCapabilities.Parse(text);
    }

    /// <summary>
    /// Attempts to read the TV's DUID via <c>shell:0 getduid</c> (up to 2 attempts) without throwing when unavailable.
    /// </summary>
    internal async Task<string?> TryGetDuidViaShellAsync(CancellationToken cancellationToken = default)
    {
        try
        {
            (string? parsed, _) = await QueryDuidViaShellWithRetryAsync(cancellationToken).ConfigureAwait(false);
            return parsed;
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception)
        {
            return null;
        }
    }

    /// <summary>
    /// Returns the TV's DUID from <c>capability</c>, falling back to <c>shell:0 getduid</c> (up to 2 attempts) when omitted.
    /// </summary>
    public async Task<string> GetDuidAsync(CancellationToken cancellationToken = default)
    {
        SdbCapabilities caps = await GetCapabilitiesAsync(cancellationToken).ConfigureAwait(false);
        if (!string.IsNullOrWhiteSpace(caps.Duid))
        {
            return caps.Duid.Trim();
        }

        (string? parsed, string lastOutput) = await QueryDuidViaShellWithRetryAsync(cancellationToken)
            .ConfigureAwait(false);
        if (!string.IsNullOrWhiteSpace(parsed))
        {
            return parsed;
        }

        throw new SdbException(
            $"Unable to determine TV DUID from SDB capability or '0 getduid' (output: '{lastOutput.Trim()}').");
    }

    private async Task<(string? Duid, string LastOutput)> QueryDuidViaShellWithRetryAsync(
        CancellationToken cancellationToken)
    {
        string lastOutput = string.Empty;
        const int maxDuidAttempts = 2;
        for (int attempt = 1; attempt <= maxDuidAttempts; attempt++)
        {
            lastOutput = await RunShellAsync("0 getduid", onOutput: null, ControlTimeout, cancellationToken)
                .ConfigureAwait(false);

            string? parsed = ParseDuidOutput(lastOutput);
            if (!string.IsNullOrWhiteSpace(parsed))
            {
                return (parsed, lastOutput);
            }

            if (attempt < maxDuidAttempts)
            {
                TimeSpan retryDelay = ControlTimeout < TimeSpan.FromMilliseconds(300)
                    ? TimeSpan.FromMilliseconds(25)
                    : TimeSpan.FromMilliseconds(150);
                await Task.Delay(retryDelay, cancellationToken).ConfigureAwait(false);
            }
        }

        return (null, lastOutput);
    }

    /// <summary>
    /// Pushes a local file (up to 128 MiB) to the TV using the SDB <c>sync:</c> service
    /// (<c>SEND</c> -&gt; chunked <c>DATA</c> -&gt; <c>DONE</c> -&gt; <c>OKAY</c>/<c>FAIL</c>).
    /// </summary>
    public async Task PushFileAsync(
        string localPath,
        string remotePath,
        int unixMode = DefaultUnixFileMode,
        Action<long, long>? onProgress = null,
        CancellationToken cancellationToken = default)
    {
        ThrowIfDisposed();
        EnsureConnected();

        if (string.IsNullOrWhiteSpace(localPath) || !File.Exists(localPath))
        {
            throw new FileNotFoundException($"Local file not found: '{localPath}'.", localPath);
        }

        ValidateRemotePath(remotePath);

        var fileInfo = new FileInfo(localPath);
        long totalBytes = fileInfo.Length;
        if (totalBytes > MaxPushFileBytes)
        {
            throw new ArgumentOutOfRangeException(
                nameof(localPath),
                $"File '{localPath}' is {totalBytes} bytes, exceeding the 128 MiB ({MaxPushFileBytes} bytes) SDB push limit.");
        }

        using CancellationTokenSource timeoutCts = CreateLinkedTimeout(InstallTimeout, cancellationToken);
        await using SdbStream stream = await OpenStreamAsync("sync:", timeoutCts.Token).ConfigureAwait(false);

        // 1. SEND "<remotePath>,<mode>"
        string sendSpec = $"{remotePath},{unixMode.ToString(CultureInfo.InvariantCulture)}";
        byte[] specBytes = Encoding.UTF8.GetBytes(sendSpec);
        byte[] sendHeader = new byte[8 + specBytes.Length];
        Encoding.ASCII.GetBytes("SEND", sendHeader.AsSpan(0, 4));
        BinaryPrimitives.WriteUInt32LittleEndian(sendHeader.AsSpan(4, 4), (uint)specBytes.Length);
        Buffer.BlockCopy(specBytes, 0, sendHeader, 8, specBytes.Length);
        await stream.WriteAsync(sendHeader, timeoutCts.Token).ConfigureAwait(false);

        // 2. Chunked DATA sub-packets (<= 65536 payload bytes, split across WRTE frames by NegotiatedMaxData)
        byte[] packetBuffer = new byte[8 + SyncDataMaxChunkBytes];
        Encoding.ASCII.GetBytes("DATA", packetBuffer.AsSpan(0, 4));

        long sentBytes = 0;
        await using (var fs = new FileStream(
            localPath,
            FileMode.Open,
            FileAccess.Read,
            FileShare.Read,
            bufferSize: SyncDataMaxChunkBytes,
            useAsync: true))
        {
            while (true)
            {
                int read = await fs.ReadAsync(
                    packetBuffer.AsMemory(8, SyncDataMaxChunkBytes),
                    timeoutCts.Token).ConfigureAwait(false);
                if (read == 0)
                {
                    break;
                }

                BinaryPrimitives.WriteUInt32LittleEndian(packetBuffer.AsSpan(4, 4), (uint)read);
                await stream.WriteAsync(packetBuffer.AsMemory(0, 8 + read), timeoutCts.Token).ConfigureAwait(false);
                sentBytes += read;
                onProgress?.Invoke(sentBytes, totalBytes);
            }
        }

        if (totalBytes == 0)
        {
            onProgress?.Invoke(0, 0);
        }

        // 3. DONE <mtime>
        long unixSeconds = new DateTimeOffset(fileInfo.LastWriteTimeUtc).ToUnixTimeSeconds();
        uint mtime = unixSeconds <= 0
            ? 0u
            : (unixSeconds > uint.MaxValue ? uint.MaxValue : (uint)unixSeconds);
        byte[] donePacket = new byte[8];
        Encoding.ASCII.GetBytes("DONE", donePacket.AsSpan(0, 4));
        BinaryPrimitives.WriteUInt32LittleEndian(donePacket.AsSpan(4, 4), mtime);
        await stream.WriteAsync(donePacket, timeoutCts.Token).ConfigureAwait(false);

        // 4. Expect OKAY or FAIL response
        byte[] responseHeader = await stream.ReadExactAsync(8, timeoutCts.Token).ConfigureAwait(false);
        string statusTag = Encoding.ASCII.GetString(responseHeader, 0, 4);
        uint statusArg = BinaryPrimitives.ReadUInt32LittleEndian(responseHeader.AsSpan(4, 4));

        if (string.Equals(statusTag, "OKAY", StringComparison.Ordinal))
        {
            if (statusArg > 0 && statusArg <= 4096)
            {
                _ = await stream.ReadExactAsync((int)statusArg, timeoutCts.Token).ConfigureAwait(false);
            }

            return;
        }

        if (string.Equals(statusTag, "FAIL", StringComparison.Ordinal))
        {
            int msgLen = (int)Math.Min(statusArg, 4096u);
            string reason = msgLen > 0
                ? Encoding.UTF8.GetString(await stream.ReadExactAsync(msgLen, timeoutCts.Token).ConfigureAwait(false))
                : "unknown sync failure";
            throw new SdbException($"SDB sync push failed for '{remotePath}': {reason}");
        }

        throw new InvalidDataException($"Unexpected SDB sync response '{statusTag}' (arg={statusArg}).");
    }

    /// <summary>
    /// Lists applications installed on the TV via <c>shell:0 vd_applist</c> (with <c>pkgcmd -l</c> fallback).
    /// </summary>
    public async Task<IReadOnlyList<SdbInstalledApp>> ListAppsAsync(CancellationToken cancellationToken = default)
    {
        string output;
        try
        {
            output = await RunShellAsync("0 vd_applist", onOutput: null, ControlTimeout, cancellationToken)
                .ConfigureAwait(false);
            if (IsUnsupportedVdCommand(output))
            {
                output = await RunShellAsync("/usr/bin/pkgcmd -l", onOutput: null, ControlTimeout, cancellationToken)
                    .ConfigureAwait(false);
            }
        }
        catch (SdbException ex) when (ex.StreamRefused)
        {
            output = await RunShellAsync("/usr/bin/pkgcmd -l", onOutput: null, ControlTimeout, cancellationToken)
                .ConfigureAwait(false);
        }

        return ParseAppList(output);
    }

    /// <summary>
    /// Parses application entries from Samsung <c>0 vd_applist</c> or <c>pkgcmd -l</c> text output.
    /// </summary>
    public static IReadOnlyList<SdbInstalledApp> ParseAppList(string? rawOutput)
    {
        var results = new List<SdbInstalledApp>();
        if (string.IsNullOrWhiteSpace(rawOutput))
        {
            return results;
        }

        string[] lines = rawOutput.Split(new[] { '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries);
        foreach (string rawLine in lines)
        {
            string line = rawLine.Trim();
            if (line.Length == 0)
            {
                continue;
            }

            // Format 1: app_title = 'Herald'   app_tizen_id = 'co.tbrkr.herald.tv' [pkg_id = '...']
            Match titleMatch = VdAppTitleRegex.Match(line);
            if (titleMatch.Success && titleMatch.Groups[2].Success)
            {
                string name = titleMatch.Groups[1].Value.Trim();
                string appId = titleMatch.Groups[2].Value.Trim();
                string pkgId = titleMatch.Groups[3].Success
                    ? titleMatch.Groups[3].Value.Trim()
                    : DerivePkgId(appId);
                results.Add(new SdbInstalledApp(name, appId, pkgId));
                continue;
            }

            // Format 2: '<name>' '<appId>' ['<pkgId>']
            Match pairMatch = QuotedAppPairRegex.Match(line);
            if (pairMatch.Success)
            {
                string name = pairMatch.Groups[1].Value.Trim();
                string appId = pairMatch.Groups[2].Value.Trim();
                string pkgId = pairMatch.Groups[3].Success
                    ? pairMatch.Groups[3].Value.Trim()
                    : DerivePkgId(appId);
                results.Add(new SdbInstalledApp(name, appId, pkgId));
                continue;
            }

            // Format 3: pkgcmd -l: pkg_type [tpk]  pkgid [co.tbrkr.herald]  name [Herald] ...
            Match pkgMatch = PkgCmdLineRegex.Match(line);
            if (pkgMatch.Success)
            {
                string pkgId = pkgMatch.Groups[1].Value.Trim();
                Match nameMatch = PkgCmdNameRegex.Match(line);
                Match appIdMatch = PkgCmdAppIdRegex.Match(line);
                string name = nameMatch.Success ? nameMatch.Groups[1].Value.Trim() : pkgId;
                string appId = appIdMatch.Success ? appIdMatch.Groups[1].Value.Trim() : pkgId;
                results.Add(new SdbInstalledApp(name, appId, pkgId));
            }
        }

        return results;
    }

    /// <summary>
    /// Installs a signed <c>.tpk</c> or <c>.wgt</c> package via <c>shell:0 vd_appinstall</c>,
    /// automatically falling back to <c>/usr/bin/pkgcmd -i</c> if <c>vd_appinstall</c> is rejected as unsupported.
    /// </summary>
    public async Task<SdbInstallResult> InstallPackageAsync(
        string packageId,
        string remotePath,
        string packageExt,
        Action<string>? onOutput = null,
        CancellationToken cancellationToken = default)
    {
        ValidateIdentifier(packageId, nameof(packageId));
        ValidateRemotePath(remotePath, nameof(remotePath));
        ValidatePackageExtension(packageExt, nameof(packageExt));

        string? vdOutput = null;
        bool shouldFallback = false;

        try
        {
            vdOutput = await RunShellAsync(
                $"0 vd_appinstall {packageId} {remotePath}",
                onOutput,
                InstallTimeout,
                cancellationToken).ConfigureAwait(false);

            if (IsUnsupportedVdCommand(vdOutput))
            {
                shouldFallback = true;
            }
        }
        catch (SdbException ex) when (ex.StreamRefused)
        {
            shouldFallback = true;
        }

        if (shouldFallback)
        {
            string pkgCmd = $"/usr/bin/pkgcmd -i -t {packageExt} -p \"{remotePath}\" -q";
            string fallbackOutput = await RunShellAsync(pkgCmd, onOutput, InstallTimeout, cancellationToken)
                .ConfigureAwait(false);
            return SdbErrorCatalog.ParseInstallOutput(fallbackOutput);
        }

        return SdbErrorCatalog.ParseInstallOutput(vdOutput);
    }

    /// <summary>
    /// Uninstalls a package via <c>shell:0 vd_appuninstall</c> with automatic <c>/usr/bin/pkgcmd -u</c> fallback.
    /// </summary>
    public async Task<SdbInstallResult> UninstallPackageAsync(
        string packageId,
        Action<string>? onOutput = null,
        CancellationToken cancellationToken = default)
    {
        ValidateIdentifier(packageId, nameof(packageId));

        string? vdOutput = null;
        bool shouldFallback = false;

        try
        {
            vdOutput = await RunShellAsync(
                $"0 vd_appuninstall {packageId}",
                onOutput,
                ControlTimeout,
                cancellationToken).ConfigureAwait(false);

            if (IsUnsupportedVdCommand(vdOutput))
            {
                shouldFallback = true;
            }
        }
        catch (SdbException ex) when (ex.StreamRefused)
        {
            shouldFallback = true;
        }

        if (shouldFallback)
        {
            string pkgCmd = $"/usr/bin/pkgcmd -u -n {packageId} -q";
            string fallbackOutput = await RunShellAsync(pkgCmd, onOutput, ControlTimeout, cancellationToken)
                .ConfigureAwait(false);
            return SdbErrorCatalog.ParseUninstallOutput(fallbackOutput);
        }

        return SdbErrorCatalog.ParseUninstallOutput(vdOutput);
    }

    /// <summary>
    /// Launches an installed application via <c>shell:0 execute &lt;appId&gt;</c> and returns the launched PID when present.
    /// Fails closed on any error/cannot/failed indicator or unrecognized/empty response.
    /// </summary>
    public async Task<int?> LaunchAppAsync(string appId, CancellationToken cancellationToken = default)
    {
        ValidateIdentifier(appId, nameof(appId));

        string output = await RunShellAsync($"0 execute {appId}", onOutput: null, ControlTimeout, cancellationToken)
            .ConfigureAwait(false);

        if (HasLaunchFailureIndicator(output))
        {
            throw new SdbException($"Failed to launch app '{appId}': {output.Trim()}");
        }

        if (TryParseLaunchedPid(output, out int pid))
        {
            return pid;
        }

        bool unambiguousSuccess =
            output.Contains("successfully launched", StringComparison.OrdinalIgnoreCase) ||
            output.Contains("val[ok]", StringComparison.OrdinalIgnoreCase) ||
            output.Contains("WAS_TRUE", StringComparison.OrdinalIgnoreCase) ||
            output.Contains("launched", StringComparison.OrdinalIgnoreCase);

        if (!unambiguousSuccess)
        {
            throw new SdbException($"Unexpected launch response for '{appId}': {output.Trim()}");
        }

        return null;
    }

    internal static bool HasLaunchFailureIndicator(string? output)
    {
        return string.IsNullOrWhiteSpace(output) ||
               output.Contains("WAS_FALSE", StringComparison.OrdinalIgnoreCase) ||
               HasLaunchNumericFailure(output) ||
               LaunchFailureRegex.IsMatch(output);
    }

    internal static bool HasLaunchNumericFailure(string output)
    {
        foreach (Match match in LaunchBracketPairStatusRegex.Matches(output))
        {
            if (!int.TryParse(match.Groups[2].Value, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out int code) ||
                code < 0)
            {
                return true;
            }
        }

        foreach (Match match in LaunchCmdRetStatusRegex.Matches(output))
        {
            if (!int.TryParse(match.Groups[1].Value, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out int code) ||
                code != 0)
            {
                return true;
            }
        }

        foreach (Match match in LaunchReturnCodeStatusRegex.Matches(output))
        {
            if (!int.TryParse(match.Groups[1].Value, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out int code) ||
                code < 0)
            {
                return true;
            }
        }

        return false;
    }

    /// <summary>
    /// Best-effort passive PID lookup via the SDB <c>appid2pid:&lt;appId&gt;</c> service.
    /// Returns <see langword="null"/> when unsupported, empty, refused, or unrecognized.
    /// </summary>
    public async Task<int?> TryGetRunningPidAsync(string appId, CancellationToken cancellationToken = default)
    {
        ValidateIdentifier(appId, nameof(appId));

        TimeSpan passiveLimit = TimeSpan.FromSeconds(2);
        TimeSpan timeout = ControlTimeout > TimeSpan.Zero && ControlTimeout < passiveLimit
            ? ControlTimeout
            : passiveLimit;
        using CancellationTokenSource timeoutCts = CreateLinkedTimeout(timeout, cancellationToken);
        try
        {
            await using SdbStream stream = await OpenStreamAsync($"appid2pid:{appId}", timeoutCts.Token)
                .ConfigureAwait(false);
            string output = await stream.ReadAllUtf8Async(maxBytes: 4096, cancellationToken: timeoutCts.Token)
                .ConfigureAwait(false);
            if (HasLaunchFailureIndicator(output))
            {
                return null;
            }

            return TryParseLaunchedPid(output, out int pid) ? pid : null;
        }
        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception)
        {
            return null;
        }
    }

    /// <summary>
    /// Parses a launched process ID from <c>shell:0 execute</c> output when present.
    /// </summary>
    public static bool TryParseLaunchedPid(string? output, out int pid)
    {
        pid = 0;
        if (string.IsNullOrWhiteSpace(output))
        {
            return false;
        }

        Match explicitMatch = PidExplicitRegex.Match(output);
        if (explicitMatch.Success)
        {
            string digits = explicitMatch.Groups[1].Success
                ? explicitMatch.Groups[1].Value
                : explicitMatch.Groups[2].Value;
            if (int.TryParse(digits, NumberStyles.None, CultureInfo.InvariantCulture, out int parsed) &&
                parsed > 0)
            {
                pid = parsed;
                return true;
            }
        }

        string[] lines = output.Split(new[] { '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries);
        foreach (string line in lines)
        {
            Match bareMatch = PidBareLineRegex.Match(line);
            if (bareMatch.Success &&
                int.TryParse(bareMatch.Groups[1].Value, NumberStyles.None, CultureInfo.InvariantCulture, out int bareParsed) &&
                bareParsed > 0)
            {
                pid = bareParsed;
                return true;
            }
        }

        return false;
    }

    /// <summary>
    /// Removes a temporary uploaded file on the TV via <c>shell:0 rmfile</c>, falling back to <c>shell:/bin/rm -f</c>.
    /// </summary>
    public async Task CleanTempAsync(string remotePath, CancellationToken cancellationToken = default)
    {
        ValidateRemotePath(remotePath, nameof(remotePath));

        bool shouldFallback = false;
        bool silentEmptyOutput = false;
        try
        {
            string output = await RunShellAsync($"0 rmfile {remotePath}", onOutput: null, ControlTimeout, cancellationToken)
                .ConfigureAwait(false);
            silentEmptyOutput = string.IsNullOrWhiteSpace(output);
            if (IsUnsupportedVdCommand(output) ||
                output.Contains("fail", StringComparison.OrdinalIgnoreCase) ||
                output.Contains("error", StringComparison.OrdinalIgnoreCase))
            {
                shouldFallback = true;
            }
        }
        catch (SdbException ex) when (ex.StreamRefused)
        {
            shouldFallback = true;
        }

        if (shouldFallback)
        {
            try
            {
                _ = await RunShellAsync($"/bin/rm -f \"{remotePath}\"", onOutput: null, ControlTimeout, cancellationToken)
                    .ConfigureAwait(false);
            }
            catch (SdbException ex) when (ex.StreamRefused && silentEmptyOutput)
            {
                // Some sdbd builds succeed silently on `0 rmfile` and disallow /bin/rm.
            }
        }
    }

    /// <summary>
    /// Executes an SDB shell command (<c>OPEN("shell:" + command)</c>) and collects UTF-8 output.
    /// </summary>
    public async Task<string> RunShellAsync(
        string command,
        Action<string>? onOutput = null,
        TimeSpan? timeout = null,
        CancellationToken cancellationToken = default)
    {
        if (string.IsNullOrWhiteSpace(command))
        {
            throw new ArgumentException("Shell command must not be empty.", nameof(command));
        }

        using CancellationTokenSource timeoutCts = CreateLinkedTimeout(timeout ?? ControlTimeout, cancellationToken);
        await using SdbStream stream = await OpenStreamAsync("shell:" + command, timeoutCts.Token).ConfigureAwait(false);
        return await stream.ReadAllUtf8Async(onOutput, cancellationToken: timeoutCts.Token).ConfigureAwait(false);
    }

    internal Task WriteWireMessageAsync(SdbMessage message, CancellationToken cancellationToken)
    {
        EnsureConnected();
        return SdbProtocol.WriteMessageAsync(_networkStream!, message, cancellationToken);
    }

    internal Task<SdbMessage?> ReadWireMessageAsync(CancellationToken cancellationToken)
    {
        EnsureConnected();
        return SdbProtocol.ReadMessageAsync(_networkStream!, cancellationToken);
    }

    internal void ReleaseStreamGate()
    {
        try
        {
            _streamGate.Release();
        }
        catch (ObjectDisposedException)
        {
        }
    }

    private static bool IsUnsupportedVdCommand(string? output)
    {
        if (string.IsNullOrWhiteSpace(output))
        {
            return true;
        }

        // Never treat real Tizen package manager error codes or completion markers as unsupported command.
        if (output.Contains("[118", StringComparison.Ordinal) ||
            output.Contains("1180", StringComparison.Ordinal) ||
            output.Contains("install completed", StringComparison.OrdinalIgnoreCase) ||
            output.Contains("uninstall completed", StringComparison.OrdinalIgnoreCase) ||
            output.Contains("val[ok]", StringComparison.OrdinalIgnoreCase) ||
            output.Contains("val[fail]", StringComparison.OrdinalIgnoreCase) ||
            output.Contains("was_install_app", StringComparison.OrdinalIgnoreCase) ||
            output.Contains("was_uninstall_app", StringComparison.OrdinalIgnoreCase) ||
            output.Contains("Author certificate", StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }

        return output.Contains("unknown command", StringComparison.OrdinalIgnoreCase) ||
               output.Contains("unsupported", StringComparison.OrdinalIgnoreCase) ||
               output.Contains("not supported", StringComparison.OrdinalIgnoreCase) ||
               output.Contains("invalid command", StringComparison.OrdinalIgnoreCase) ||
               output.Contains("no such command", StringComparison.OrdinalIgnoreCase) ||
               output.Contains("not found", StringComparison.OrdinalIgnoreCase) ||
               output.Contains("cannot execute", StringComparison.OrdinalIgnoreCase);
    }

    private static string DerivePkgId(string appId)
    {
        Match m = TizenTenCharPrefixRegex.Match(appId);
        return m.Success ? m.Groups[1].Value : appId;
    }

    private static string? ParseDuidOutput(string output)
    {
        if (string.IsNullOrWhiteSpace(output))
        {
            return null;
        }

        string[] lines = output.Split(new[] { '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries);
        foreach (string rawLine in lines)
        {
            string line = rawLine.Trim();
            if (line.Length == 0 ||
                line.StartsWith("closed", StringComparison.OrdinalIgnoreCase) ||
                line.StartsWith("error", StringComparison.OrdinalIgnoreCase) ||
                line.StartsWith("fail", StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }

            if (line.StartsWith("duid", StringComparison.OrdinalIgnoreCase))
            {
                int sep = line.IndexOfAny(new[] { ':', '=' });
                if (sep >= 0)
                {
                    string candidate = line.Substring(sep + 1).Trim();
                    if (candidate.Length > 0)
                    {
                        return candidate;
                    }
                }
            }

            return line;
        }

        return null;
    }

    private static CancellationTokenSource CreateLinkedTimeout(TimeSpan timeout, CancellationToken cancellationToken)
    {
        var cts = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
        if (timeout > TimeSpan.Zero && timeout != Timeout.InfiniteTimeSpan)
        {
            cts.CancelAfter(timeout);
        }

        return cts;
    }

    private void EnsureConnected()
    {
        if (!IsConnected)
        {
            throw new InvalidOperationException("SdbClient is not connected. Call ConnectAsync first.");
        }
    }

    private void ThrowIfDisposed()
    {
        if (_disposed)
        {
            throw new ObjectDisposedException(nameof(SdbClient));
        }
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        try { _networkStream?.Dispose(); } catch { }
        try { _tcp?.Dispose(); } catch { }
        _networkStream = null;
        _tcp = null;
        _streamGate.Dispose();
    }

    public ValueTask DisposeAsync()
    {
        Dispose();
        return ValueTask.CompletedTask;
    }
}
