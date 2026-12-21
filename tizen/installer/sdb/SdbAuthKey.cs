using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Numerics;
using System.Security.Cryptography;
using System.Text;

namespace Herald.TizenInstaller.Sdb;

/// <summary>
/// RSA-2048 host authentication key for Samsung SDB (<c>secure_protocol:enabled</c>) handshakes.
/// Implements exact Samsung <c>sdb 4.2.36</c> / ADB <c>adb_auth_host.c</c> wire encoding:
/// prehashed SHA-1 PKCS#1 v1.5 token signing (<c>RSA_sign(NID_sha1, token, 20, ...)</c>) and
/// the 524-byte little-endian Montgomery <c>RSAPublicKey</c> structure.
/// </summary>
public sealed class SdbAuthKey : IDisposable
{
    public const int KeySizeBits = 2048;
    public const int ModulusBytes = KeySizeBits / 8; // 256
    public const int ModulusWords = KeySizeBits / 32; // 64
    public const int PublicKeyStructBytes = 4 + 4 + ModulusBytes + ModulusBytes + 4; // 524
    public const string DefaultKeyComment = "herald@tizen-installer";

    private readonly RSA _rsa;
    private bool _disposed;

    private SdbAuthKey(RSA rsa)
    {
        _rsa = rsa;
    }

    public static SdbAuthKey Generate()
    {
        RSA rsa = RSA.Create(KeySizeBits);
        return new SdbAuthKey(rsa);
    }

    public static SdbAuthKey FromPkcs8Pem(string pem)
    {
        if (string.IsNullOrWhiteSpace(pem))
        {
            throw new InvalidDataException("SDB authentication key PEM is empty.");
        }

        if (pem.Length > SdbAuthKeyStore.MaxKeyFileBytes)
        {
            throw new InvalidDataException(
                $"SDB authentication key PEM exceeds maximum allowed size ({SdbAuthKeyStore.MaxKeyFileBytes} bytes).");
        }

        RSA rsa = RSA.Create();
        try
        {
            rsa.ImportFromPem(pem);
            if (rsa.KeySize != KeySizeBits)
            {
                throw new InvalidDataException(
                    $"SDB authentication key must be RSA-{KeySizeBits} (got RSA-{rsa.KeySize}).");
            }

            RSAParameters parameters = rsa.ExportParameters(includePrivateParameters: true);
            if (parameters.Modulus is null || parameters.Modulus.Length != ModulusBytes ||
                parameters.Exponent is null || parameters.Exponent.Length is < 1 or > 4 ||
                parameters.D is null || parameters.D.Length == 0)
            {
                throw new InvalidDataException("SDB authentication key PEM does not contain a valid RSA-2048 private key.");
            }

            return new SdbAuthKey(rsa);
        }
        catch (InvalidDataException)
        {
            rsa.Dispose();
            throw;
        }
        catch (Exception ex) when (ex is CryptographicException or ArgumentException or FormatException)
        {
            rsa.Dispose();
            throw new InvalidDataException("Failed to parse SDB authentication key PEM.", ex);
        }
    }

    public string ExportPkcs8Pem()
    {
        ThrowIfDisposed();
        return _rsa.ExportPkcs8PrivateKeyPem();
    }

    /// <summary>
    /// Signs a 20-byte SDB <c>AUTH_TOKEN</c> challenge using prehashed SHA-1 PKCS#1 v1.5,
    /// matching OpenSSL <c>RSA_sign(NID_sha1, token, 20, ...)</c> in official Samsung <c>sdb 4.2.36</c>.
    /// </summary>
    public byte[] SignToken(ReadOnlySpan<byte> token)
    {
        ThrowIfDisposed();
        if (token.Length != SdbProtocol.AuthTokenLength)
        {
            throw new ArgumentException(
                $"SDB AUTH token must be exactly {SdbProtocol.AuthTokenLength} bytes (got {token.Length}).",
                nameof(token));
        }

        return _rsa.SignHash(token.ToArray(), HashAlgorithmName.SHA1, RSASignaturePadding.Pkcs1);
    }

    /// <summary>
    /// Encodes this key's public parameters into the exact 524-byte little-endian Android/SDB
    /// <c>RSAPublicKey</c> binary layout (<c>uint32 len=64, uint32 n0inv, uint32 n[64], uint32 rr[64], uint32 e</c>).
    /// </summary>
    public byte[] EncodeAndroidPublicKeyStruct()
    {
        ThrowIfDisposed();
        RSAParameters parameters = _rsa.ExportParameters(includePrivateParameters: false);
        if (parameters.Modulus is null || parameters.Modulus.Length != ModulusBytes)
        {
            throw new CryptographicException($"Expected {ModulusBytes}-byte RSA modulus.");
        }

        if (parameters.Exponent is null || parameters.Exponent.Length is < 1 or > 4)
        {
            throw new CryptographicException("RSA public exponent must fit in a 32-bit unsigned integer.");
        }

        var modulus = new BigInteger(parameters.Modulus, isUnsigned: true, isBigEndian: true);
        byte[] nLe = new byte[ModulusBytes];
        if (!modulus.TryWriteBytes(nLe, out _, isUnsigned: true, isBigEndian: false))
        {
            throw new CryptographicException("Failed to serialize RSA modulus to 256-byte little-endian buffer.");
        }

        uint n0 = BinaryPrimitives.ReadUInt32LittleEndian(nLe.AsSpan(0, 4));
        if ((n0 & 1u) == 0u)
        {
            throw new CryptographicException("RSA modulus must be odd.");
        }

        uint n0inv = ComputeNegativeModularInverseMod2Pow32(n0);

        BigInteger r = BigInteger.One << KeySizeBits;
        BigInteger rr = BigInteger.ModPow(r, 2, modulus);
        byte[] rrLe = new byte[ModulusBytes];
        if (!rr.TryWriteBytes(rrLe, out _, isUnsigned: true, isBigEndian: false))
        {
            throw new CryptographicException("Failed to serialize Montgomery R^2 mod N to 256-byte little-endian buffer.");
        }

        uint exponent = 0;
        foreach (byte b in parameters.Exponent)
        {
            exponent = (exponent << 8) | b;
        }

        byte[] output = new byte[PublicKeyStructBytes];
        BinaryPrimitives.WriteUInt32LittleEndian(output.AsSpan(0, 4), ModulusWords);
        BinaryPrimitives.WriteUInt32LittleEndian(output.AsSpan(4, 4), n0inv);
        Buffer.BlockCopy(nLe, 0, output, 8, ModulusBytes);
        Buffer.BlockCopy(rrLe, 0, output, 8 + ModulusBytes, ModulusBytes);
        BinaryPrimitives.WriteUInt32LittleEndian(output.AsSpan(8 + ModulusBytes + ModulusBytes, 4), exponent);
        return output;
    }

    /// <summary>
    /// Formats the null-terminated <c>AUTH_RSAPUBLICKEY</c> wire payload
    /// (<c>base64(RSAPublicKey) + " " + comment + "\0"</c>).
    /// </summary>
    public byte[] EncodePublicKeyPayload(string comment = DefaultKeyComment)
    {
        ThrowIfDisposed();
        if (string.IsNullOrWhiteSpace(comment))
        {
            throw new ArgumentException("SDB public key comment must not be empty.", nameof(comment));
        }

        string trimmed = comment.Trim();
        foreach (char ch in trimmed)
        {
            if (ch < 0x20 || ch > 0x7E)
            {
                throw new ArgumentException("SDB public key comment must contain printable ASCII characters only.", nameof(comment));
            }
        }

        string b64 = Convert.ToBase64String(EncodeAndroidPublicKeyStruct());
        return Encoding.UTF8.GetBytes($"{b64} {trimmed}\0");
    }

    internal static uint ComputeNegativeModularInverseMod2Pow32(uint n0)
    {
        // Newton-Raphson inversion modulo 2^32 for odd n0: inv * n0 == 1 (mod 2^32),
        // then n0inv = -inv (mod 2^32) so unchecked(n0inv * n0) == uint.MaxValue (-1 mod 2^32).
        uint inv = 1u;
        for (int i = 0; i < 5; i++)
        {
            inv = unchecked(inv * (2u - unchecked(n0 * inv)));
        }

        return unchecked(0u - inv);
    }

    private void ThrowIfDisposed()
    {
        if (_disposed)
        {
            throw new ObjectDisposedException(nameof(SdbAuthKey));
        }
    }

    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        _rsa.Dispose();
    }
}

/// <summary>
/// Persists a single host RSA-2048 SDB authentication key (<c>&lt;dataDir&gt;/sdb.key</c>)
/// with <c>0600</c> Unix permissions, atomic creation, and cross-process locking.
/// Created lazily only when a TV actually requests SDB RSA <c>AUTH</c>.
/// </summary>
public static class SdbAuthKeyStore
{
    public const string KeyFileName = "sdb.key";
    public const int MaxKeyFileBytes = 16 * 1024;

    private static readonly ConcurrentDictionary<string, SemaphoreSlim> ProcessLocks = new(StringComparer.Ordinal);
    private static readonly TimeSpan LockTimeout = TimeSpan.FromSeconds(30);

    public static string GetKeyPath(string dataDir)
    {
        if (string.IsNullOrWhiteSpace(dataDir))
        {
            throw new ArgumentException("Data directory is required.", nameof(dataDir));
        }

        return Path.Combine(Path.GetFullPath(dataDir.Trim()), KeyFileName);
    }

    /// <summary>
    /// Returns a lazy provider that loads or creates <c>&lt;dataDir&gt;/sdb.key</c> only when invoked.
    /// Non-AUTH TVs never trigger key generation or disk writes.
    /// </summary>
    public static Func<SdbAuthKey> CreateLazyProvider(string dataDir)
    {
        if (string.IsNullOrWhiteSpace(dataDir))
        {
            throw new ArgumentException("Data directory is required.", nameof(dataDir));
        }

        string normalizedDir = Path.GetFullPath(dataDir.Trim());
        return () => LoadOrCreate(normalizedDir);
    }

    /// <summary>
    /// Atomically loads <c>&lt;dataDir&gt;/sdb.key</c> if present (failing closed on symlinks or corruption),
    /// or generates and saves a new RSA-2048 key with <c>0600</c> Unix permissions when absent.
    /// </summary>
    public static SdbAuthKey LoadOrCreate(string dataDir)
    {
        if (string.IsNullOrWhiteSpace(dataDir))
        {
            throw new ArgumentException("Data directory is required.", nameof(dataDir));
        }

        string fullDir = Path.GetFullPath(dataDir.Trim());
        EnsureRestrictedDirectory(fullDir);

        string keyPath = Path.Combine(fullDir, KeyFileName);
        string lockPath = Path.Combine(fullDir, "." + KeyFileName + ".lock");

        SemaphoreSlim processGate = ProcessLocks.GetOrAdd(keyPath, static _ => new SemaphoreSlim(1, 1));
        if (!processGate.Wait(LockTimeout))
        {
            throw new TimeoutException($"Timed out waiting for in-process lock on '{keyPath}'.");
        }

        FileStream? fileLock = null;
        try
        {
            fileLock = AcquireFileLock(lockPath, LockTimeout);

            if (new FileInfo(keyPath).LinkTarget is not null)
            {
                throw new InvalidDataException($"Refusing to read symlink SDB key file '{keyPath}'.");
            }

            if (File.Exists(keyPath))
            {
                return ReadValidatedExistingKey(keyPath);
            }

            SdbAuthKey generated = SdbAuthKey.Generate();
            string tempPath = Path.Combine(fullDir, $".{KeyFileName}.tmp.{Guid.NewGuid():N}");
            try
            {
                string pem = generated.ExportPkcs8Pem();
                byte[] pemBytes = Encoding.UTF8.GetBytes(pem);
                var createOptions = new FileStreamOptions
                {
                    Mode = FileMode.CreateNew,
                    Access = FileAccess.Write,
                    Share = FileShare.None
                };
                if (!OperatingSystem.IsWindows())
                {
                    createOptions.UnixCreateMode = UnixFileMode.UserRead | UnixFileMode.UserWrite;
                }

                using (var fs = new FileStream(tempPath, createOptions))
                {
                    fs.Write(pemBytes, 0, pemBytes.Length);
                    fs.Flush(flushToDisk: true);
                }

                if (!OperatingSystem.IsWindows())
                {
                    File.SetUnixFileMode(tempPath, UnixFileMode.UserRead | UnixFileMode.UserWrite);
                }

                File.Move(tempPath, keyPath, overwrite: false);
                return generated;
            }
            catch
            {
                generated.Dispose();
                TryDeleteFile(tempPath);
                throw;
            }
        }
        finally
        {
            fileLock?.Dispose();
            processGate.Release();
        }
    }

    private static SdbAuthKey ReadValidatedExistingKey(string keyPath)
    {
        var info = new FileInfo(keyPath);
        if (info.LinkTarget is not null)
        {
            throw new InvalidDataException($"Refusing to read symlink SDB key file '{keyPath}'.");
        }

        if (info.Length == 0 || info.Length > MaxKeyFileBytes)
        {
            throw new InvalidDataException(
                $"SDB key file '{keyPath}' has invalid size {info.Length} bytes (expected 1..{MaxKeyFileBytes}).");
        }

        string pem = File.ReadAllText(keyPath, Encoding.UTF8);
        return SdbAuthKey.FromPkcs8Pem(pem);
    }

    private static FileStream AcquireFileLock(string lockPath, TimeSpan timeout)
    {
        DateTimeOffset deadline = DateTimeOffset.UtcNow + timeout;
        while (true)
        {
            try
            {
                var options = new FileStreamOptions
                {
                    Mode = FileMode.OpenOrCreate,
                    Access = FileAccess.ReadWrite,
                    Share = FileShare.None
                };
                if (!OperatingSystem.IsWindows())
                {
                    options.UnixCreateMode = UnixFileMode.UserRead | UnixFileMode.UserWrite;
                }

                return new FileStream(lockPath, options);
            }
            catch (IOException) when (DateTimeOffset.UtcNow < deadline)
            {
                Thread.Sleep(25);
            }
        }
    }

    private static void EnsureRestrictedDirectory(string directoryPath)
    {
        Directory.CreateDirectory(directoryPath);
        if (!OperatingSystem.IsWindows())
        {
            try
            {
                File.SetUnixFileMode(
                    directoryPath,
                    UnixFileMode.UserRead | UnixFileMode.UserWrite | UnixFileMode.UserExecute);
            }
            catch (UnauthorizedAccessException)
            {
                // Preserve pre-existing system directory permissions (e.g., container /data mount).
            }
        }
    }

    private static void TryDeleteFile(string path)
    {
        try
        {
            if (File.Exists(path))
            {
                File.Delete(path);
            }
        }
        catch
        {
            // Best-effort cleanup.
        }
    }
}
