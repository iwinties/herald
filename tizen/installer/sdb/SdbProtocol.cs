using System.Buffers;
using System.Buffers.Binary;
using System.Text;

namespace Herald.TizenInstaller.Sdb;

/// <summary>
/// SDB (Smart Development Bridge) wire command identifiers (little-endian 4-byte ASCII).
/// </summary>
public enum SdbCommand : uint
{
    SYNC = 0x434e5953u,
    CNXN = 0x4e584e43u,
    OPEN = 0x4e45504fu,
    OKAY = 0x59414b4fu,
    CLSE = 0x45534c43u,
    WRTE = 0x45545257u,
    AUTH = 0x48545541u
}

/// <summary>
/// Represents a single framed SDB packet (24-byte header + optional payload).
/// </summary>
public sealed class SdbMessage
{
    public SdbMessage(SdbCommand command, uint arg0, uint arg1, byte[]? payload = null)
    {
        Command = command;
        Arg0 = arg0;
        Arg1 = arg1;
        Payload = payload ?? Array.Empty<byte>();
    }

    public SdbCommand Command { get; }
    public uint Arg0 { get; }
    public uint Arg1 { get; }
    public byte[] Payload { get; }
    public uint DataLength => (uint)Payload.Length;
    public uint DataCheck => SdbProtocol.ComputeDataCheck(Payload);
    public uint Magic => SdbProtocol.ComputeMagic(Command);

    public string GetPayloadUtf8(bool trimNullTerminator = true)
    {
        if (Payload.Length == 0)
        {
            return string.Empty;
        }

        int len = Payload.Length;
        if (trimNullTerminator)
        {
            while (len > 0 && Payload[len - 1] == 0)
            {
                len--;
            }
        }

        return Encoding.UTF8.GetString(Payload, 0, len);
    }

    public override string ToString()
    {
        return $"{SdbProtocol.FormatCommand((uint)Command)}(arg0={Arg0}, arg1={Arg1}, len={Payload.Length})";
    }
}

/// <summary>
/// Clean-room implementation of the 24-byte little-endian SDB wire framing protocol.
/// </summary>
public static class SdbProtocol
{
    public const int HeaderSize = 24;
    public const uint ProtocolVersion = 0x01000000u;
    public const int MaxData = 65536;
    public const int MinMaxData = 4096;
    public const int MaxIncomingDataLength = 1_048_576;
    public const uint AuthToken = 1u;
    public const uint AuthSignature = 2u;
    public const uint AuthRsaPublicKey = 3u;
    public const int AuthTokenLength = 20;
    public const int MaxAuthRounds = 4;

    /// <summary>
    /// Computes the SDB payload checksum: additive unsigned byte sum modulo 2^32 (NOT CRC-32).
    /// </summary>
    public static uint ComputeDataCheck(ReadOnlySpan<byte> payload)
    {
        uint sum = 0;
        for (int i = 0; i < payload.Length; i++)
        {
            sum = unchecked(sum + payload[i]);
        }

        return sum;
    }

    /// <summary>
    /// Computes the SDB header magic field (<c>command ^ 0xFFFFFFFF</c>).
    /// </summary>
    public static uint ComputeMagic(uint command) => command ^ 0xFFFFFFFFu;

    /// <summary>
    /// Computes the SDB header magic field (<c>(uint)command ^ 0xFFFFFFFF</c>).
    /// </summary>
    public static uint ComputeMagic(SdbCommand command) => ((uint)command) ^ 0xFFFFFFFFu;

    /// <summary>
    /// Serializes a 24-byte little-endian SDB header into <paramref name="destination"/>.
    /// </summary>
    public static void WriteHeader(
        SdbCommand command,
        uint arg0,
        uint arg1,
        ReadOnlySpan<byte> payload,
        Span<byte> destination)
    {
        if (destination.Length < HeaderSize)
        {
            throw new ArgumentException($"Destination buffer must be at least {HeaderSize} bytes.", nameof(destination));
        }

        if (payload.Length > MaxIncomingDataLength)
        {
            throw new ArgumentOutOfRangeException(
                nameof(payload),
                $"SDB payload length {payload.Length} exceeds maximum frame size {MaxIncomingDataLength}.");
        }

        uint cmd = (uint)command;
        BinaryPrimitives.WriteUInt32LittleEndian(destination.Slice(0, 4), cmd);
        BinaryPrimitives.WriteUInt32LittleEndian(destination.Slice(4, 4), arg0);
        BinaryPrimitives.WriteUInt32LittleEndian(destination.Slice(8, 4), arg1);
        BinaryPrimitives.WriteUInt32LittleEndian(destination.Slice(12, 4), (uint)payload.Length);
        BinaryPrimitives.WriteUInt32LittleEndian(destination.Slice(16, 4), ComputeDataCheck(payload));
        BinaryPrimitives.WriteUInt32LittleEndian(destination.Slice(20, 4), ComputeMagic(cmd));
    }

    /// <summary>
    /// Serializes an <see cref="SdbMessage"/> to a contiguous wire frame (24-byte header + payload).
    /// </summary>
    public static byte[] Serialize(SdbMessage message)
    {
        ArgumentNullException.ThrowIfNull(message);
        byte[] payload = message.Payload;
        if (payload.Length > MaxIncomingDataLength)
        {
            throw new ArgumentOutOfRangeException(
                nameof(message),
                $"SDB payload length {payload.Length} exceeds maximum frame size {MaxIncomingDataLength}.");
        }

        byte[] frame = new byte[HeaderSize + payload.Length];
        WriteHeader(message.Command, message.Arg0, message.Arg1, payload, frame.AsSpan(0, HeaderSize));
        if (payload.Length > 0)
        {
            Buffer.BlockCopy(payload, 0, frame, HeaderSize, payload.Length);
        }

        return frame;
    }

    /// <summary>
    /// Parses and validates a 24-byte little-endian SDB header.
    /// Throws <see cref="InvalidDataException"/> on bad magic or oversized payload length.
    /// </summary>
    public static void ParseAndValidateHeader(
        ReadOnlySpan<byte> header,
        out SdbCommand command,
        out uint arg0,
        out uint arg1,
        out uint dataLength,
        out uint dataCheck,
        out uint magic)
    {
        if (header.Length < HeaderSize)
        {
            throw new InvalidDataException($"SDB header truncated: expected {HeaderSize} bytes, got {header.Length}.");
        }

        uint cmdRaw = BinaryPrimitives.ReadUInt32LittleEndian(header.Slice(0, 4));
        arg0 = BinaryPrimitives.ReadUInt32LittleEndian(header.Slice(4, 4));
        arg1 = BinaryPrimitives.ReadUInt32LittleEndian(header.Slice(8, 4));
        dataLength = BinaryPrimitives.ReadUInt32LittleEndian(header.Slice(12, 4));
        dataCheck = BinaryPrimitives.ReadUInt32LittleEndian(header.Slice(16, 4));
        magic = BinaryPrimitives.ReadUInt32LittleEndian(header.Slice(20, 4));

        uint expectedMagic = ComputeMagic(cmdRaw);
        if (magic != expectedMagic)
        {
            throw new InvalidDataException(
                $"Invalid SDB header magic for command 0x{cmdRaw:x8}: expected 0x{expectedMagic:x8}, got 0x{magic:x8}.");
        }

        if (dataLength > MaxIncomingDataLength)
        {
            throw new InvalidDataException(
                $"SDB frame payload length {dataLength} exceeds maximum allowed size {MaxIncomingDataLength}.");
        }

        command = (SdbCommand)cmdRaw;
    }

    /// <summary>
    /// Validates payload bytes against the header's additive checksum.
    /// Throws <see cref="InvalidDataException"/> on mismatch.
    /// </summary>
    public static void ValidatePayloadChecksum(ReadOnlySpan<byte> payload, uint expectedDataCheck)
    {
        uint actual = ComputeDataCheck(payload);
        if (actual != expectedDataCheck)
        {
            throw new InvalidDataException(
                $"Invalid SDB payload checksum: expected 0x{expectedDataCheck:x8}, actual 0x{actual:x8}.");
        }
    }

    /// <summary>
    /// Deserializes and validates a complete SDB frame from a byte span.
    /// </summary>
    public static SdbMessage Deserialize(ReadOnlySpan<byte> frame)
    {
        ParseAndValidateHeader(
            frame,
            out SdbCommand command,
            out uint arg0,
            out uint arg1,
            out uint dataLength,
            out uint dataCheck,
            out _);

        int requiredLength = HeaderSize + (int)dataLength;
        if (frame.Length < requiredLength)
        {
            throw new InvalidDataException(
                $"Truncated SDB frame: expected {requiredLength} bytes, got {frame.Length}.");
        }

        ReadOnlySpan<byte> payloadSpan = frame.Slice(HeaderSize, (int)dataLength);
        ValidatePayloadChecksum(payloadSpan, dataCheck);

        byte[] payload = dataLength == 0 ? Array.Empty<byte>() : payloadSpan.ToArray();
        return new SdbMessage(command, arg0, arg1, payload);
    }

    /// <summary>
    /// Writes a framed SDB message to <paramref name="stream"/>.
    /// </summary>
    public static async Task WriteMessageAsync(
        Stream stream,
        SdbMessage message,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(stream);
        ArgumentNullException.ThrowIfNull(message);

        byte[] payload = message.Payload;
        if (payload.Length > MaxIncomingDataLength)
        {
            throw new ArgumentOutOfRangeException(
                nameof(message),
                $"SDB payload length {payload.Length} exceeds maximum frame size {MaxIncomingDataLength}.");
        }

        int total = HeaderSize + payload.Length;
        byte[] rented = ArrayPool<byte>.Shared.Rent(total);
        try
        {
            WriteHeader(message.Command, message.Arg0, message.Arg1, payload, rented.AsSpan(0, HeaderSize));
            if (payload.Length > 0)
            {
                Buffer.BlockCopy(payload, 0, rented, HeaderSize, payload.Length);
            }

            await stream.WriteAsync(rented.AsMemory(0, total), cancellationToken).ConfigureAwait(false);
            await stream.FlushAsync(cancellationToken).ConfigureAwait(false);
        }
        finally
        {
            ArrayPool<byte>.Shared.Return(rented);
        }
    }

    /// <summary>
    /// Reads and validates a single SDB message from <paramref name="stream"/>.
    /// Returns <see langword="null"/> on clean EOF before the first header byte.
    /// Throws <see cref="EndOfStreamException"/> on truncated frames and <see cref="InvalidDataException"/>
    /// on bad magic, oversized length, or bad checksum.
    /// </summary>
    public static async Task<SdbMessage?> ReadMessageAsync(
        Stream stream,
        CancellationToken cancellationToken = default)
    {
        ArgumentNullException.ThrowIfNull(stream);

        byte[] header = new byte[HeaderSize];
        int firstRead = await stream.ReadAsync(header.AsMemory(0, HeaderSize), cancellationToken).ConfigureAwait(false);
        if (firstRead == 0)
        {
            return null;
        }

        int offset = firstRead;
        while (offset < HeaderSize)
        {
            int n = await stream.ReadAsync(header.AsMemory(offset, HeaderSize - offset), cancellationToken).ConfigureAwait(false);
            if (n == 0)
            {
                throw new EndOfStreamException(
                    $"Unexpected EOF while reading SDB header ({offset}/{HeaderSize} bytes received).");
            }

            offset += n;
        }

        ParseAndValidateHeader(
            header,
            out SdbCommand command,
            out uint arg0,
            out uint arg1,
            out uint dataLength,
            out uint dataCheck,
            out _);

        byte[] payload = dataLength == 0 ? Array.Empty<byte>() : new byte[dataLength];
        if (dataLength > 0)
        {
            int payloadOffset = 0;
            while (payloadOffset < payload.Length)
            {
                int n = await stream.ReadAsync(
                    payload.AsMemory(payloadOffset, payload.Length - payloadOffset),
                    cancellationToken).ConfigureAwait(false);
                if (n == 0)
                {
                    throw new EndOfStreamException(
                        $"Unexpected EOF while reading SDB payload ({payloadOffset}/{payload.Length} bytes received).");
                }

                payloadOffset += n;
            }
        }

        ValidatePayloadChecksum(payload, dataCheck);
        return new SdbMessage(command, arg0, arg1, payload);
    }

    /// <summary>
    /// Formats a 32-bit little-endian command identifier as printable ASCII when possible.
    /// </summary>
    public static string FormatCommand(uint command)
    {
        Span<byte> bytes = stackalloc byte[4];
        BinaryPrimitives.WriteUInt32LittleEndian(bytes, command);
        for (int i = 0; i < 4; i++)
        {
            if (bytes[i] < 0x20 || bytes[i] > 0x7E)
            {
                return $"0x{command:x8}";
            }
        }

        return Encoding.ASCII.GetString(bytes);
    }
}
