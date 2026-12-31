using System.Diagnostics;
using System.Globalization;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace Herald.TizenInstaller.Sdb;

/// <summary>
/// Device metadata parsed from Samsung TV REST API (<c>GET http://&lt;ip&gt;:8001/api/v2/</c>).
/// </summary>
public sealed record TvRestInfo(
    string? Name,
    string? ModelName,
    string? Os,
    string? DeveloperMode,
    string? DeveloperIp,
    string? WifiMac,
    string? PowerState,
    string? DeviceId)
{
    public bool IsDeveloperModeEnabled =>
        string.Equals(DeveloperMode?.Trim(), "1", StringComparison.Ordinal) ||
        string.Equals(DeveloperMode?.Trim(), "true", StringComparison.OrdinalIgnoreCase);
}

/// <summary>
/// Verified bootstrap metadata from a running Herald receiver (<c>GET https://&lt;ip&gt;:7979/v1/info</c>).
/// </summary>
public sealed record HeraldReceiverInfo(
    string App,
    string? Version,
    string? Edition,
    int? Api,
    string CertSha256,
    string? PinSha256,
    string? DeviceId,
    string? Name,
    string? Model,
    bool? PairingAllowed,
    bool? CompanionV1,
    string GroupedFingerprint,
    bool? Busy = null);

/// <summary>
/// Normalized, privacy-safe classification codes for probing Herald's HTTPS <c>:7979/v1/info</c> endpoint.
/// </summary>
public static class HeraldProbeOutcome
{
    public const string Ok = "ok";
    public const string ConnectionRefused = "connection_refused";
    public const string Timeout = "timeout";
    public const string Unreachable = "unreachable";
    public const string Reset = "reset";
    public const string TlsError = "tls_error";
    public const string HttpError = "http_error";
    public const string InvalidJson = "invalid_json";
    public const string WrongApp = "wrong_app";
    public const string CertMismatch = "cert_mismatch";
    public const string Oversize = "oversize";
    public const string Skipped = "skipped";
    public const string Unknown = "unknown";
}

/// <summary>
/// Typed outcome of probing a TV's Herald HTTPS <c>/v1/info</c> endpoint.
/// </summary>
public sealed record HeraldProbeResult(
    HeraldReceiverInfo? Info,
    string Outcome,
    int? HttpStatus = null,
    int ElapsedMs = 0);

/// <summary>
/// Combined discovery, capability, Herald receiver, and Developer Mode readiness snapshot for a single TV host.
/// </summary>
public sealed record DiscoveredTv(
    string Ip,
    TvRestInfo? RestInfo,
    SdbCapabilities? SdbCapabilities,
    HeraldReceiverInfo? HeraldInfo,
    TvReadinessReport Readiness,
    string? SdbError = null,
    HeraldProbeResult? HeraldProbe = null)
{
    public string DisplayName => RestInfo?.Name ?? HeraldInfo?.Name ?? SdbCapabilities?.ModelName ?? Ip;
    public string? Duid => SdbCapabilities?.Duid;
    public string? PlatformVersion => SdbCapabilities?.PlatformVersion;
}

/// <summary>
/// LAN discovery and readiness prober for Samsung Tizen TVs (SSDP + RFC 6762 mDNS + REST :8001 + HTTPS :7979 + SDB :26101).
/// </summary>
public static class TvDiscovery
{
    public const int DefaultRestPort = 8001;
    public const int DefaultHeraldPort = 7979;
    public const int DefaultSdbPort = SdbClient.DefaultPort;
    public const int MaxRestResponseBytes = 65_536;
    public const int MaxHeraldResponseBytes = 65_536;
    public const int MaxDiscoveryCandidates = 64;
    public const int MaxProbeConcurrency = 8;

    public const string SsdpMulticastAddress = "239.255.255.250";
    public const int SsdpPort = 1900;
    public const string SsdpTargetDial = "urn:dial-multiscreen-org:service:dial:1";
    public const string SsdpTargetSamsungRcr = "urn:samsung.com:device:RemoteControlReceiver:1";

    public const string MdnsMulticastAddress = "224.0.0.251";
    public const int MdnsPort = 5353;
    public const string MdnsHeraldServiceType = "_herald._tcp.local";

    private static readonly TimeSpan RestProbeTimeout = TimeSpan.FromSeconds(3);
    private static readonly TimeSpan HeraldProbeTimeout = TimeSpan.FromMilliseconds(2500);
    private static readonly TimeSpan SdbProbeTimeout = TimeSpan.FromSeconds(3);
    private const int MaxDnsPointerHops = 16;

    /// <summary>
    /// Enumerates non-loopback, operational (<c>Up</c>), IPv4 unicast addresses on local LAN interfaces,
    /// excluding link-local <c>169.254.0.0/16</c> and virtual container/VPN bridge interfaces when physical/VLAN
    /// LAN interfaces are present. RFC 1918 private LAN addresses are listed first.
    /// </summary>
    public static IReadOnlyList<string> GetLocalLanAddresses()
    {
        var preferredPrivate = new List<string>();
        var preferredOther = new List<string>();
        var fallbackPrivate = new List<string>();
        var fallbackOther = new List<string>();
        var seenPreferred = new HashSet<string>(StringComparer.Ordinal);
        var seenFallback = new HashSet<string>(StringComparer.Ordinal);

        try
        {
            foreach (NetworkInterface ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up ||
                    ni.NetworkInterfaceType == NetworkInterfaceType.Loopback)
                {
                    continue;
                }

                bool excluded = ni.NetworkInterfaceType == NetworkInterfaceType.Tunnel ||
                                IsExcludedInterfaceName(ni.Name);

                IPInterfaceProperties props;
                try
                {
                    props = ni.GetIPProperties();
                }
                catch (Exception)
                {
                    continue;
                }

                foreach (UnicastIPAddressInformation ua in props.UnicastAddresses)
                {
                    IPAddress addr = ua.Address;
                    if (addr.AddressFamily != AddressFamily.InterNetwork || IPAddress.IsLoopback(addr))
                    {
                        continue;
                    }

                    byte[] bytes = addr.GetAddressBytes();
                    if (bytes.Length != 4)
                    {
                        continue;
                    }

                    // Exclude APIPA link-local 169.254.0.0/16.
                    if (bytes[0] == 169 && bytes[1] == 254)
                    {
                        continue;
                    }

                    string text = addr.ToString();
                    bool isPrivate = IsPrivateLanIpv4(addr);

                    if (seenFallback.Add(text))
                    {
                        if (isPrivate)
                        {
                            fallbackPrivate.Add(text);
                        }
                        else
                        {
                            fallbackOther.Add(text);
                        }
                    }

                    if (!excluded && seenPreferred.Add(text))
                    {
                        if (isPrivate)
                        {
                            preferredPrivate.Add(text);
                        }
                        else
                        {
                            preferredOther.Add(text);
                        }
                    }
                }
            }
        }
        catch (Exception)
        {
            // Interface enumeration may fail in heavily sandboxed environments.
        }

        if (preferredPrivate.Count > 0 || preferredOther.Count > 0)
        {
            preferredPrivate.AddRange(preferredOther);
            return preferredPrivate;
        }

        fallbackPrivate.AddRange(fallbackOther);
        return fallbackPrivate;
    }

    /// <summary>
    /// Returns <see langword="true"/> when <paramref name="interfaceName"/> identifies a virtual container bridge,
    /// veth pair, hypervisor bridge, or VPN tunnel interface that should not be advertised as a Samsung TV Host PC IP.
    /// </summary>
    public static bool IsExcludedInterfaceName(string? interfaceName)
    {
        if (string.IsNullOrWhiteSpace(interfaceName))
        {
            return false;
        }

        string name = interfaceName.Trim();

        // Docker user-defined bridges use "br-<12 lowercase hex chars>"; preserve standard bridges like "br0" / "br-lan".
        if (name.StartsWith("br-", StringComparison.OrdinalIgnoreCase) &&
            name.Length == 15 &&
            IsHexString(name.AsSpan(3)))
        {
            return true;
        }

        string[] excludedPrefixes =
        {
            "docker",
            "veth",
            "virbr",
            "cni",
            "flannel",
            "podman",
            "kube",
            "cilium",
            "hassio",
            "tailscale",
            "utun",
            "tun",
            "tap",
            "wg",
            "zt"
        };

        foreach (string prefix in excludedPrefixes)
        {
            if (name.StartsWith(prefix, StringComparison.OrdinalIgnoreCase))
            {
                return true;
            }
        }

        return false;
    }

    /// <summary>
    /// Selects the local IPv4 address best matching <paramref name="targetIp"/> on multi-homed or multi-VLAN hosts:
    /// prefers the OS kernel routing-table source IP (via non-sending UDP route lookup) when it matches
    /// <paramref name="localLanAddresses"/>, then falls back to longest subnet prefix match (<c>/24</c>, then <c>/16</c>),
    /// and finally the first local address.
    /// </summary>
    public static string? ResolvePreferredLocalIp(
        string? targetIp,
        IReadOnlyList<string>? localLanAddresses,
        Func<IPAddress, IPAddress?>? routeLookup = null)
    {
        if (localLanAddresses is null || localLanAddresses.Count == 0)
        {
            return null;
        }

        if (localLanAddresses.Count == 1)
        {
            return localLanAddresses[0];
        }

        if (!string.IsNullOrWhiteSpace(targetIp) &&
            IPAddress.TryParse(targetIp.Trim(), out IPAddress? targetAddr) &&
            targetAddr.AddressFamily == AddressFamily.InterNetwork &&
            !IPAddress.IsLoopback(targetAddr))
        {
            Func<IPAddress, IPAddress?> lookup = routeLookup ?? TryResolveRoutedLocalIpv4;
            IPAddress? routed = null;
            try
            {
                routed = lookup(targetAddr);
            }
            catch (Exception)
            {
                routed = null;
            }

            if (routed is not null &&
                routed.AddressFamily == AddressFamily.InterNetwork &&
                !IPAddress.IsLoopback(routed) &&
                !routed.Equals(IPAddress.Any))
            {
                string? matchedRouted = TvReadinessEvaluator.FindMatchingLocalIp(routed.ToString(), localLanAddresses);
                if (matchedRouted is not null)
                {
                    return matchedRouted;
                }
            }

            byte[] targetBytes = targetAddr.GetAddressBytes();
            string? same24 = null;
            string? same16 = null;
            foreach (string candidate in localLanAddresses)
            {
                if (!IPAddress.TryParse(candidate?.Trim(), out IPAddress? candAddr) ||
                    candAddr.AddressFamily != AddressFamily.InterNetwork)
                {
                    continue;
                }

                byte[] cb = candAddr.GetAddressBytes();
                if (cb.Length != 4)
                {
                    continue;
                }

                if (same24 is null &&
                    cb[0] == targetBytes[0] &&
                    cb[1] == targetBytes[1] &&
                    cb[2] == targetBytes[2])
                {
                    same24 = candAddr.ToString();
                }
                else if (same16 is null &&
                         cb[0] == targetBytes[0] &&
                         cb[1] == targetBytes[1])
                {
                    same16 = candAddr.ToString();
                }
            }

            if (same24 is not null)
            {
                return same24;
            }

            if (same16 is not null)
            {
                return same16;
            }
        }

        return localLanAddresses[0];
    }

    private static IPAddress? TryResolveRoutedLocalIpv4(IPAddress targetAddr)
    {
        if (targetAddr.AddressFamily != AddressFamily.InterNetwork || IPAddress.IsLoopback(targetAddr))
        {
            return null;
        }

        try
        {
            using var socket = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
            socket.Connect(new IPEndPoint(targetAddr, DefaultSdbPort));
            if (socket.LocalEndPoint is IPEndPoint localEp &&
                localEp.Address.AddressFamily == AddressFamily.InterNetwork &&
                !IPAddress.IsLoopback(localEp.Address) &&
                !localEp.Address.Equals(IPAddress.Any))
            {
                byte[] b = localEp.Address.GetAddressBytes();
                if (b.Length == 4 && !(b[0] == 169 && b[1] == 254))
                {
                    return localEp.Address;
                }
            }
        }
        catch (Exception)
        {
            // Routing table lookup may fail when no route exists or in restricted sandboxes.
        }

        return null;
    }

    private static bool IsHexString(ReadOnlySpan<char> chars)
    {
        if (chars.Length == 0)
        {
            return false;
        }

        foreach (char c in chars)
        {
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')))
            {
                return false;
            }
        }

        return true;
    }

    /// <summary>
    /// Returns <see langword="true"/> when <paramref name="address"/> is an RFC 1918 private IPv4 LAN address.
    /// </summary>
    public static bool IsPrivateLanIpv4(IPAddress address)
    {
        if (address.AddressFamily != AddressFamily.InterNetwork || IPAddress.IsLoopback(address))
        {
            return false;
        }

        byte[] b = address.GetAddressBytes();
        if (b.Length != 4)
        {
            return false;
        }

        return b[0] == 10 ||
               (b[0] == 172 && b[1] >= 16 && b[1] <= 31) ||
               (b[0] == 192 && b[1] == 168);
    }

    /// <summary>
    /// Discovers Samsung TVs and running Herald receivers on the local LAN via SSDP and mDNS,
    /// then probes up to 64 unique private-LAN hosts with concurrency 8.
    /// </summary>
    public static Task<IReadOnlyList<DiscoveredTv>> ScanAsync(
        TimeSpan timeout,
        CancellationToken ct = default)
    {
        return ScanAsync(
            timeout,
            DefaultRestPort,
            DefaultHeraldPort,
            DefaultSdbPort,
            probeSdb: false,
            requiredApiVersion: null,
            ct,
            sdbAuthKeyProvider: null);
    }

    /// <summary>
    /// Discovers Samsung TVs and running Herald receivers on the local LAN with configurable probe ports and options.
    /// </summary>
    public static async Task<IReadOnlyList<DiscoveredTv>> ScanAsync(
        TimeSpan timeout,
        int restPort,
        int heraldPort,
        int sdbPort,
        bool probeSdb,
        string? requiredApiVersion,
        CancellationToken ct = default,
        Func<SdbAuthKey>? sdbAuthKeyProvider = null)
    {
        TimeSpan effectiveTimeout = timeout <= TimeSpan.Zero
            ? TimeSpan.FromSeconds(3)
            : (timeout > TimeSpan.FromSeconds(30) ? TimeSpan.FromSeconds(30) : timeout);

        IReadOnlyList<string> localIps = GetLocalLanAddresses();
        var localIpSet = new HashSet<string>(localIps, StringComparer.Ordinal);
        var candidateLock = new object();
        var candidates = new List<string>();
        var candidateSet = new HashSet<string>(StringComparer.Ordinal);

        void TryAddCandidate(IPAddress? addr)
        {
            if (addr is null || !IsPrivateLanIpv4(addr))
            {
                return;
            }

            string text = addr.ToString();
            if (localIpSet.Contains(text))
            {
                return;
            }

            lock (candidateLock)
            {
                if (candidates.Count >= MaxDiscoveryCandidates)
                {
                    return;
                }

                if (candidateSet.Add(text))
                {
                    candidates.Add(text);
                }
            }
        }

        // Run SSDP M-SEARCH and mDNS PTR discovery concurrently for the allotted listen window.
        Task ssdpTask = CollectSsdpCandidatesAsync(effectiveTimeout, localIps, TryAddCandidate, ct);
        Task mdnsTask = CollectMdnsCandidatesAsync(effectiveTimeout, localIps, TryAddCandidate, ct);
        await Task.WhenAll(ssdpTask, mdnsTask).ConfigureAwait(false);

        List<string> snapshot;
        lock (candidateLock)
        {
            snapshot = new List<string>(candidates);
        }

        if (snapshot.Count == 0)
        {
            return Array.Empty<DiscoveredTv>();
        }

        using var sem = new SemaphoreSlim(MaxProbeConcurrency, MaxProbeConcurrency);
        var discovered = new List<DiscoveredTv>();
        var resultLock = new object();

        Task[] probeTasks = snapshot.Select(async ip =>
        {
            await sem.WaitAsync(ct).ConfigureAwait(false);
            try
            {
                DiscoveredTv result = await ProbeHostAsync(
                    ip,
                    restPort,
                    heraldPort,
                    sdbPort,
                    probeSdb,
                    localIps,
                    requiredApiVersion,
                    ct,
                    sdbAuthKeyProvider).ConfigureAwait(false);

                bool isNonTizenHeraldOnly =
                    result.RestInfo is null &&
                    result.SdbCapabilities is null &&
                    result.HeraldInfo is not null &&
                    !string.IsNullOrWhiteSpace(result.HeraldInfo.Edition) &&
                    !string.Equals(result.HeraldInfo.Edition.Trim(), "tizen", StringComparison.OrdinalIgnoreCase);

                if (!isNonTizenHeraldOnly &&
                    (result.RestInfo is not null || result.HeraldInfo is not null || result.SdbCapabilities is not null))
                {
                    lock (resultLock)
                    {
                        discovered.Add(result);
                    }
                }
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception)
            {
                // Ignore individual unreachable/failed hosts during LAN scan.
            }
            finally
            {
                sem.Release();
            }
        }).ToArray();

        await Task.WhenAll(probeTasks).ConfigureAwait(false);

        discovered.Sort((a, b) =>
        {
            int stateCmp = a.Readiness.State.CompareTo(b.Readiness.State);
            return stateCmp != 0 ? stateCmp : string.CompareOrdinal(a.Ip, b.Ip);
        });

        return discovered;
    }

    /// <summary>
    /// Probes a single TV host on Samsung REST (<c>:8001/api/v2/</c>), Herald (<c>:7979/v1/info</c>),
    /// and conditionally SDB (<c>:26101</c>).
    /// </summary>
    public static Task<DiscoveredTv> ProbeHostAsync(
        string ip,
        int restPort = DefaultRestPort,
        int heraldPort = DefaultHeraldPort,
        int sdbPort = DefaultSdbPort,
        bool probeSdb = false,
        CancellationToken ct = default)
    {
        return ProbeHostAsync(
            ip,
            restPort,
            heraldPort,
            sdbPort,
            probeSdb,
            localLanAddresses: null,
            requiredApiVersion: null,
            ct,
            sdbAuthKeyProvider: null);
    }

    /// <summary>
    /// Probes a single TV host with explicit local LAN IP overrides and optional package <c>api-version</c> compatibility check.
    /// </summary>
    public static async Task<DiscoveredTv> ProbeHostAsync(
        string ip,
        int restPort,
        int heraldPort,
        int sdbPort,
        bool probeSdb,
        IReadOnlyList<string>? localLanAddresses,
        string? requiredApiVersion,
        CancellationToken ct = default,
        Func<SdbAuthKey>? sdbAuthKeyProvider = null)
    {
        if (string.IsNullOrWhiteSpace(ip))
        {
            throw new ArgumentException("IP address must not be empty.", nameof(ip));
        }

        string targetIp = ip.Trim();
        if (Uri.CheckHostName(targetIp) == UriHostNameType.Unknown)
        {
            throw new ArgumentException($"Invalid target host or IP address '{targetIp}'.", nameof(ip));
        }
        IReadOnlyList<string> localIps = localLanAddresses ?? GetLocalLanAddresses();
        string? preferredHostIp = ResolvePreferredLocalIp(targetIp, localIps);
        if (localLanAddresses is null &&
            IPAddress.TryParse(targetIp, out IPAddress? parsedTarget) &&
            parsedTarget.AddressFamily == AddressFamily.InterNetwork &&
            !IPAddress.IsLoopback(parsedTarget))
        {
            IPAddress? routedIp = TryResolveRoutedLocalIpv4(parsedTarget);
            if (routedIp is not null)
            {
                string routedText = routedIp.ToString();
                if (!TvReadinessEvaluator.MatchesAnyLocalIp(routedText, localIps))
                {
                    var expanded = new List<string>(localIps.Count + 1) { routedText };
                    expanded.AddRange(localIps);
                    localIps = expanded;
                }

                preferredHostIp = routedText;
            }
        }

        Task<TvRestInfo?> restTask = ProbeRestInfoAsync(targetIp, restPort, ct);
        Task<HeraldProbeResult> heraldTask = ProbeHeraldDetailedAsync(targetIp, heraldPort, HeraldProbeTimeout, ct);
        await Task.WhenAll(restTask, heraldTask).ConfigureAwait(false);

        TvRestInfo? restInfo = await restTask.ConfigureAwait(false);
        HeraldProbeResult heraldProbe = await heraldTask.ConfigureAwait(false);
        HeraldReceiverInfo? heraldInfo = heraldProbe.Info;

        SdbCapabilities? sdbCapabilities = null;
        string? sdbError = null;

        bool shouldProbeSdb = probeSdb ||
                              (restInfo is { IsDeveloperModeEnabled: true } &&
                               TvReadinessEvaluator.MatchesAnyLocalIp(restInfo.DeveloperIp, localIps));

        if (shouldProbeSdb)
        {
            try
            {
                await using var client = new SdbClient(
                    targetIp,
                    sdbPort,
                    controlTimeout: SdbProbeTimeout,
                    authKeyProvider: sdbAuthKeyProvider);
                await client.ConnectAsync(ct).ConfigureAwait(false);
                sdbCapabilities = await client.GetCapabilitiesAsync(ct).ConfigureAwait(false);
                if (string.IsNullOrWhiteSpace(sdbCapabilities.Duid))
                {
                    string? fallbackDuid = await client.TryGetDuidViaShellAsync(ct).ConfigureAwait(false);
                    if (!string.IsNullOrWhiteSpace(fallbackDuid))
                    {
                        sdbCapabilities = sdbCapabilities with { Duid = fallbackDuid };
                    }
                }
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                throw;
            }
            catch (Exception ex)
            {
                sdbError = ex.Message;
            }
        }

        TvReadinessReport readiness = TvReadinessEvaluator.Evaluate(
            restInfo,
            sdbCapabilities,
            heraldInfo,
            localIps,
            requiredApiVersion,
            preferredHostIp);

        return new DiscoveredTv(
            Ip: targetIp,
            RestInfo: restInfo,
            SdbCapabilities: sdbCapabilities,
            HeraldInfo: heraldInfo,
            Readiness: readiness,
            SdbError: sdbError,
            HeraldProbe: heraldProbe);
    }

    /// <summary>
    /// Builds an SSDP <c>M-SEARCH</c> UDP payload for the given search target (<c>ST</c>).
    /// </summary>
    public static byte[] BuildSsdpSearchPacket(string searchTarget, int mxSeconds = 2)
    {
        int mx = Math.Clamp(mxSeconds, 1, 5);
        string msg =
            "M-SEARCH * HTTP/1.1\r\n" +
            $"HOST: {SsdpMulticastAddress}:{SsdpPort}\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            $"MX: {mx.ToString(CultureInfo.InvariantCulture)}\r\n" +
            $"ST: {searchTarget}\r\n" +
            "\r\n";
        return Encoding.ASCII.GetBytes(msg);
    }

    /// <summary>
    /// Extracts an IPv4 address from the <c>LOCATION:</c> header of an SSDP response packet, if present.
    /// </summary>
    public static bool TryParseSsdpLocationHost(string responseText, out IPAddress? address)
    {
        address = null;
        if (string.IsNullOrWhiteSpace(responseText))
        {
            return false;
        }

        string[] lines = responseText.Split(new[] { "\r\n", "\n" }, StringSplitOptions.RemoveEmptyEntries);
        foreach (string line in lines)
        {
            int colon = line.IndexOf(':');
            if (colon <= 0)
            {
                continue;
            }

            string header = line.Substring(0, colon).Trim();
            if (!string.Equals(header, "LOCATION", StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }

            string value = line.Substring(colon + 1).Trim();
            if (Uri.TryCreate(value, UriKind.Absolute, out Uri? uri) &&
                IPAddress.TryParse(uri.Host, out IPAddress? parsed) &&
                parsed.AddressFamily == AddressFamily.InterNetwork)
            {
                address = parsed;
                return true;
            }
        }

        return false;
    }

    /// <summary>
    /// Builds an RFC 6762 mDNS PTR query packet for <paramref name="serviceType"/> (default <c>_herald._tcp.local</c>)
    /// with the QU (unicast response) bit set so responders reply directly to ephemeral ports.
    /// </summary>
    public static byte[] BuildMdnsPtrQuery(string serviceType = MdnsHeraldServiceType)
    {
        byte[] qname = EncodeDnsName(serviceType);
        byte[] packet = new byte[12 + qname.Length + 4];
        // Transaction ID = 0, Flags = 0 (standard query), QDCOUNT = 1, AN/NS/AR = 0
        packet[4] = 0x00;
        packet[5] = 0x01;
        Buffer.BlockCopy(qname, 0, packet, 12, qname.Length);
        int pos = 12 + qname.Length;
        // QTYPE = PTR (12)
        packet[pos] = 0x00;
        packet[pos + 1] = 0x0C;
        // QCLASS = IN (1) | QU (0x8000) -> 0x8001
        packet[pos + 2] = 0x80;
        packet[pos + 3] = 0x01;
        return packet;
    }

    /// <summary>
    /// Parses an RFC 6762 mDNS response packet and returns all IPv4 addresses carried in non-zero-TTL <c>A</c> records.
    /// </summary>
    public static IReadOnlyList<IPAddress> ParseMdnsResponseIpv4Addresses(ReadOnlySpan<byte> packet)
    {
        var result = new List<IPAddress>();
        if (packet.Length < 12)
        {
            return result;
        }

        ushort flags = ReadU16BigEndian(packet, 2);
        // Must be a DNS response (QR = 1).
        if ((flags & 0x8000) == 0)
        {
            return result;
        }

        int qdCount = ReadU16BigEndian(packet, 4);
        int anCount = ReadU16BigEndian(packet, 6);
        int nsCount = ReadU16BigEndian(packet, 8);
        int arCount = ReadU16BigEndian(packet, 10);

        int offset = 12;
        for (int i = 0; i < qdCount; i++)
        {
            if (!TrySkipDnsName(packet, ref offset) || offset + 4 > packet.Length)
            {
                return result;
            }

            offset += 4;
        }

        int totalRecords = Math.Min(anCount + nsCount + arCount, 256);
        for (int i = 0; i < totalRecords; i++)
        {
            if (!TrySkipDnsName(packet, ref offset) || offset + 10 > packet.Length)
            {
                break;
            }

            ushort type = ReadU16BigEndian(packet, offset);
            ushort rrClass = (ushort)(ReadU16BigEndian(packet, offset + 2) & 0x7FFF);
            uint ttl = ReadU32BigEndian(packet, offset + 4);
            ushort rdLength = ReadU16BigEndian(packet, offset + 8);
            offset += 10;

            if (offset + rdLength > packet.Length)
            {
                break;
            }

            if (type == 1 && rrClass == 1 && rdLength == 4 && ttl > 0)
            {
                var ip = new IPAddress(packet.Slice(offset, 4));
                if (!result.Any(existing => existing.Equals(ip)))
                {
                    result.Add(ip);
                }
            }

            offset += rdLength;
        }

        return result;
    }

    /// <summary>
    /// Parses the JSON response body from Samsung <c>/api/v2/</c>.
    /// </summary>
    public static TvRestInfo? ParseRestInfoJson(string json)
    {
        if (string.IsNullOrWhiteSpace(json))
        {
            return null;
        }

        try
        {
            using JsonDocument doc = JsonDocument.Parse(json);
            JsonElement root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
            {
                return null;
            }

            bool hasDevice = root.TryGetProperty("device", out JsonElement device) &&
                             device.ValueKind == JsonValueKind.Object;
            if (!hasDevice)
            {
                return null;
            }

            string? name = ReadJsonStringOrScalar(device, "name") ?? ReadJsonStringOrScalar(root, "name");
            string? modelName = ReadJsonStringOrScalar(device, "modelName") ?? ReadJsonStringOrScalar(device, "model");
            string? os = ReadJsonStringOrScalar(device, "OS") ?? ReadJsonStringOrScalar(device, "os");
            string? devMode = ReadJsonStringOrScalar(device, "developerMode");
            string? devIp = ReadJsonStringOrScalar(device, "developerIP");
            string? wifiMac = ReadJsonStringOrScalar(device, "wifiMac");
            string? powerState = ReadJsonStringOrScalar(device, "PowerState") ?? ReadJsonStringOrScalar(device, "powerState");
            string? deviceId = ReadJsonStringOrScalar(device, "id") ?? ReadJsonStringOrScalar(root, "id");

            if (name is null && modelName is null && os is null && devMode is null && devIp is null && deviceId is null)
            {
                return null;
            }

            return new TvRestInfo(
                Name: name,
                ModelName: modelName,
                Os: os,
                DeveloperMode: devMode,
                DeveloperIp: devIp,
                WifiMac: wifiMac,
                PowerState: powerState,
                DeviceId: deviceId);
        }
        catch (JsonException)
        {
            return null;
        }
    }

    /// <summary>
    /// Parses and cryptographically validates a Herald <c>/v1/info</c> JSON response against the observed TLS leaf certificate SHA-256.
    /// Fails closed (returns <see langword="null"/>) unless <c>app == "herald"</c> and <c>cert_sha256</c> matches <paramref name="observedLeafCertSha256"/>.
    /// </summary>
    public static HeraldReceiverInfo? ParseAndVerifyHeraldInfoJson(string json, string? observedLeafCertSha256)
    {
        return ParseAndVerifyHeraldInfoDetailed(json, observedLeafCertSha256).Info;
    }

    internal static (HeraldReceiverInfo? Info, string Outcome) ParseAndVerifyHeraldInfoDetailed(
        string json,
        string? observedLeafCertSha256)
    {
        if (string.IsNullOrWhiteSpace(json))
        {
            return (null, HeraldProbeOutcome.InvalidJson);
        }

        if (string.IsNullOrWhiteSpace(observedLeafCertSha256))
        {
            return (null, HeraldProbeOutcome.CertMismatch);
        }

        string expectedHex = observedLeafCertSha256.Trim().ToLowerInvariant();
        if (expectedHex.Length != 64 || !IsLowerHex(expectedHex))
        {
            return (null, HeraldProbeOutcome.CertMismatch);
        }

        try
        {
            using JsonDocument doc = JsonDocument.Parse(json);
            JsonElement root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
            {
                return (null, HeraldProbeOutcome.InvalidJson);
            }

            string? app = ReadJsonStringOrScalar(root, "app");
            if (!string.Equals(app, "herald", StringComparison.Ordinal))
            {
                return (null, HeraldProbeOutcome.WrongApp);
            }

            string? claimedCertSha = ReadJsonStringOrScalar(root, "cert_sha256")?.Trim().ToLowerInvariant();
            if (string.IsNullOrEmpty(claimedCertSha) ||
                claimedCertSha.Length != 64 ||
                !string.Equals(claimedCertSha, expectedHex, StringComparison.Ordinal))
            {
                return (null, HeraldProbeOutcome.CertMismatch);
            }

            var info = new HeraldReceiverInfo(
                App: app!,
                Version: ReadJsonStringOrScalar(root, "version"),
                Edition: ReadJsonStringOrScalar(root, "edition"),
                Api: ReadJsonInt(root, "api"),
                CertSha256: expectedHex,
                PinSha256: ReadJsonStringOrScalar(root, "pin_sha256"),
                DeviceId: ReadJsonStringOrScalar(root, "id"),
                Name: ReadJsonStringOrScalar(root, "name"),
                Model: ReadJsonStringOrScalar(root, "model"),
                PairingAllowed: ReadJsonBool(root, "pairing"),
                CompanionV1: ReadJsonBool(root, "companion_v1"),
                GroupedFingerprint: FormatGroupedFingerprint(expectedHex),
                Busy: ReadJsonBool(root, "busy"));
            return (info, HeraldProbeOutcome.Ok);
        }
        catch (JsonException)
        {
            return (null, HeraldProbeOutcome.InvalidJson);
        }
    }

    private static async Task<TvRestInfo?> ProbeRestInfoAsync(string ip, int restPort, CancellationToken ct)
    {
        if (restPort is < 1 or > 65535)
        {
            return null;
        }

        using var handler = new HttpClientHandler
        {
            AllowAutoRedirect = false,
            UseProxy = false
        };
        using var http = new HttpClient(handler) { Timeout = RestProbeTimeout };
        using var reqCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        reqCts.CancelAfter(RestProbeTimeout);

        try
        {
            string url = $"http://{FormatHostForUri(ip)}:{restPort}/api/v2/";
            using HttpResponseMessage response = await http
                .GetAsync(url, HttpCompletionOption.ResponseHeadersRead, reqCts.Token)
                .ConfigureAwait(false);
            if (!response.IsSuccessStatusCode)
            {
                return null;
            }

            string? body = await ReadBoundedUtf8Async(response.Content, MaxRestResponseBytes, reqCts.Token)
                .ConfigureAwait(false);
            return body is null ? null : ParseRestInfoJson(body);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception)
        {
            return null;
        }
    }

    /// <summary>
    /// Probes Herald's HTTPS <c>/v1/info</c> endpoint and returns a typed, privacy-safe outcome
    /// distinguishing connection refusal, timeouts, TLS failures, HTTP errors, and verification mismatches.
    /// </summary>
    public static async Task<HeraldProbeResult> ProbeHeraldDetailedAsync(
        string ip,
        int heraldPort,
        TimeSpan? timeout = null,
        CancellationToken ct = default)
    {
        if (heraldPort is < 1 or > 65535)
        {
            return new HeraldProbeResult(null, HeraldProbeOutcome.Skipped, null, 0);
        }

        TimeSpan effectiveTimeout = timeout.HasValue && timeout.Value > TimeSpan.Zero
            ? timeout.Value
            : HeraldProbeTimeout;
        var sw = Stopwatch.StartNew();

        string? observedLeafSha256 = null;
        using var handler = new HttpClientHandler
        {
            AllowAutoRedirect = false,
            UseProxy = false,
            ServerCertificateCustomValidationCallback = (_, certificate, _, _) =>
            {
                if (certificate is null)
                {
                    return false;
                }

                byte[] rawDer = certificate.GetRawCertData();
                if (rawDer is null || rawDer.Length == 0)
                {
                    return false;
                }

                observedLeafSha256 = Convert.ToHexString(SHA256.HashData(rawDer)).ToLowerInvariant();
                return true;
            }
        };

        using var http = new HttpClient(handler) { Timeout = effectiveTimeout };
        using var reqCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        reqCts.CancelAfter(effectiveTimeout);

        try
        {
            string url = $"https://{FormatHostForUri(ip)}:{heraldPort}/v1/info";
            using HttpResponseMessage response = await http
                .GetAsync(url, HttpCompletionOption.ResponseHeadersRead, reqCts.Token)
                .ConfigureAwait(false);
            int statusCode = (int)response.StatusCode;
            if (!response.IsSuccessStatusCode)
            {
                return new HeraldProbeResult(null, HeraldProbeOutcome.HttpError, statusCode, (int)sw.ElapsedMilliseconds);
            }

            (string? body, bool exceededLimit) = await ReadBoundedUtf8DetailedAsync(
                    response.Content,
                    MaxHeraldResponseBytes,
                    reqCts.Token)
                .ConfigureAwait(false);
            if (exceededLimit)
            {
                return new HeraldProbeResult(null, HeraldProbeOutcome.Oversize, statusCode, (int)sw.ElapsedMilliseconds);
            }

            if (body is null)
            {
                return new HeraldProbeResult(null, HeraldProbeOutcome.InvalidJson, statusCode, (int)sw.ElapsedMilliseconds);
            }

            (HeraldReceiverInfo? info, string outcome) = ParseAndVerifyHeraldInfoDetailed(body, observedLeafSha256);
            return new HeraldProbeResult(info, outcome, statusCode, (int)sw.ElapsedMilliseconds);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (Exception ex)
        {
            string outcome = ClassifyHeraldProbeException(ex, ct.IsCancellationRequested);
            return new HeraldProbeResult(null, outcome, null, (int)sw.ElapsedMilliseconds);
        }
    }

    internal static string ClassifyHeraldProbeException(Exception ex, bool callerCancelled)
    {
        if (ex is OperationCanceledException && !callerCancelled)
        {
            return HeraldProbeOutcome.Timeout;
        }

        for (Exception? cur = ex; cur is not null; cur = cur.InnerException)
        {
            if (cur is AuthenticationException)
            {
                return HeraldProbeOutcome.TlsError;
            }

            if (cur is SocketException sock)
            {
                return sock.SocketErrorCode switch
                {
                    SocketError.ConnectionRefused => HeraldProbeOutcome.ConnectionRefused,
                    SocketError.TimedOut => HeraldProbeOutcome.Timeout,
                    SocketError.ConnectionReset or SocketError.ConnectionAborted or SocketError.Shutdown => HeraldProbeOutcome.Reset,
                    SocketError.HostUnreachable or SocketError.NetworkUnreachable or SocketError.HostNotFound or SocketError.NoData => HeraldProbeOutcome.Unreachable,
                    _ => HeraldProbeOutcome.Unknown
                };
            }

            if (cur is HttpRequestException httpEx)
            {
                if (httpEx.HttpRequestError == HttpRequestError.SecureConnectionError)
                {
                    return HeraldProbeOutcome.TlsError;
                }

                if (httpEx.HttpRequestError == HttpRequestError.NameResolutionError)
                {
                    return HeraldProbeOutcome.Unreachable;
                }

                if (httpEx.HttpRequestError == HttpRequestError.ResponseEnded)
                {
                    return HeraldProbeOutcome.Reset;
                }
            }
        }

        string msg = ex.ToString();
        if (msg.Contains("SSL", StringComparison.OrdinalIgnoreCase) ||
            msg.Contains("TLS", StringComparison.OrdinalIgnoreCase) ||
            msg.Contains("handshake", StringComparison.OrdinalIgnoreCase) ||
            msg.Contains("certificate", StringComparison.OrdinalIgnoreCase))
        {
            return HeraldProbeOutcome.TlsError;
        }

        if (ex is TaskCanceledException or TimeoutException)
        {
            return HeraldProbeOutcome.Timeout;
        }

        return HeraldProbeOutcome.Unknown;
    }

    private static async Task CollectSsdpCandidatesAsync(
        TimeSpan timeout,
        IReadOnlyList<string> localIps,
        Action<IPAddress?> onCandidate,
        CancellationToken ct)
    {
        var bindAddresses = BuildBindAddresses(localIps);
        byte[] dialProbe = BuildSsdpSearchPacket(SsdpTargetDial, mxSeconds: Math.Clamp((int)Math.Ceiling(timeout.TotalSeconds), 1, 3));
        byte[] samsungProbe = BuildSsdpSearchPacket(SsdpTargetSamsungRcr, mxSeconds: Math.Clamp((int)Math.Ceiling(timeout.TotalSeconds), 1, 3));
        var multicastTarget = new IPEndPoint(IPAddress.Parse(SsdpMulticastAddress), SsdpPort);

        Task[] tasks = bindAddresses.Select(async bindIp =>
        {
            using var udp = CreateEphemeralUdpClient(bindIp);
            if (udp is null)
            {
                return;
            }

            try
            {
                await udp.SendAsync(dialProbe, multicastTarget, ct).ConfigureAwait(false);
                await udp.SendAsync(samsungProbe, multicastTarget, ct).ConfigureAwait(false);
            }
            catch (Exception)
            {
                return;
            }

            using var listenCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            listenCts.CancelAfter(timeout);

            while (!listenCts.IsCancellationRequested)
            {
                try
                {
                    UdpReceiveResult received = await udp.ReceiveAsync(listenCts.Token).ConfigureAwait(false);
                    onCandidate(received.RemoteEndPoint.Address);

                    string text = Encoding.UTF8.GetString(received.Buffer);
                    if (TryParseSsdpLocationHost(text, out IPAddress? locIp))
                    {
                        onCandidate(locIp);
                    }
                }
                catch (OperationCanceledException)
                {
                    break;
                }
                catch (Exception)
                {
                    break;
                }
            }
        }).ToArray();

        await Task.WhenAll(tasks).ConfigureAwait(false);
    }

    private static async Task CollectMdnsCandidatesAsync(
        TimeSpan timeout,
        IReadOnlyList<string> localIps,
        Action<IPAddress?> onCandidate,
        CancellationToken ct)
    {
        var bindAddresses = BuildBindAddresses(localIps);
        byte[] query = BuildMdnsPtrQuery(MdnsHeraldServiceType);
        var multicastTarget = new IPEndPoint(IPAddress.Parse(MdnsMulticastAddress), MdnsPort);

        Task[] tasks = bindAddresses.Select(async bindIp =>
        {
            using var udp = CreateEphemeralUdpClient(bindIp);
            if (udp is null)
            {
                return;
            }

            try
            {
                await udp.SendAsync(query, multicastTarget, ct).ConfigureAwait(false);
            }
            catch (Exception)
            {
                return;
            }

            using var listenCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            listenCts.CancelAfter(timeout);

            while (!listenCts.IsCancellationRequested)
            {
                try
                {
                    UdpReceiveResult received = await udp.ReceiveAsync(listenCts.Token).ConfigureAwait(false);
                    onCandidate(received.RemoteEndPoint.Address);

                    foreach (IPAddress ip in ParseMdnsResponseIpv4Addresses(received.Buffer))
                    {
                        onCandidate(ip);
                    }
                }
                catch (OperationCanceledException)
                {
                    break;
                }
                catch (Exception)
                {
                    break;
                }
            }
        }).ToArray();

        await Task.WhenAll(tasks).ConfigureAwait(false);
    }

    private static List<IPAddress> BuildBindAddresses(IReadOnlyList<string> localIps)
    {
        var result = new List<IPAddress>();
        foreach (string ip in localIps)
        {
            if (IPAddress.TryParse(ip, out IPAddress? parsed) && parsed.AddressFamily == AddressFamily.InterNetwork)
            {
                result.Add(parsed);
            }
        }

        if (result.Count == 0)
        {
            result.Add(IPAddress.Any);
        }

        return result;
    }

    private static UdpClient? CreateEphemeralUdpClient(IPAddress bindAddress)
    {
        try
        {
            var udp = new UdpClient(new IPEndPoint(bindAddress, 0));
            if (!bindAddress.Equals(IPAddress.Any))
            {
                try
                {
                    udp.Client.SetSocketOption(
                        SocketOptionLevel.IP,
                        SocketOptionName.MulticastInterface,
                        bindAddress.GetAddressBytes());
                }
                catch (Exception)
                {
                    // Best-effort: some platforms/sandboxes may restrict IP_MULTICAST_IF.
                }
            }
            udp.Client.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.MulticastTimeToLive, 4);
            return udp;
        }
        catch (Exception)
        {
            return null;
        }
    }

    private static async Task<string?> ReadBoundedUtf8Async(
        HttpContent content,
        int maxBytes,
        CancellationToken ct)
    {
        (string? body, _) = await ReadBoundedUtf8DetailedAsync(content, maxBytes, ct).ConfigureAwait(false);
        return body;
    }

    private static async Task<(string? Body, bool ExceededLimit)> ReadBoundedUtf8DetailedAsync(
        HttpContent content,
        int maxBytes,
        CancellationToken ct)
    {
        if (content.Headers.ContentLength is long cl && cl > maxBytes)
        {
            return (null, true);
        }

        await using Stream stream = await content.ReadAsStreamAsync(ct).ConfigureAwait(false);
        using var ms = new MemoryStream(Math.Min(maxBytes, 8192));
        byte[] buffer = new byte[4096];
        int total = 0;

        while (true)
        {
            int toRead = Math.Min(buffer.Length, (maxBytes - total) + 1);
            int n = await stream.ReadAsync(buffer.AsMemory(0, toRead), ct).ConfigureAwait(false);
            if (n == 0)
            {
                break;
            }

            total += n;
            if (total > maxBytes)
            {
                return (null, true);
            }

            ms.Write(buffer, 0, n);
        }

        return (Encoding.UTF8.GetString(ms.GetBuffer(), 0, (int)ms.Length), false);
    }

    private static byte[] EncodeDnsName(string fqdn)
    {
        using var ms = new MemoryStream(64);
        string trimmed = (fqdn ?? string.Empty).Trim().TrimEnd('.');
        if (trimmed.Length > 0)
        {
            foreach (string label in trimmed.Split('.'))
            {
                byte[] raw = Encoding.UTF8.GetBytes(label);
                if (raw.Length is 0 or > 63)
                {
                    throw new ArgumentException($"Invalid DNS label '{label}' in '{fqdn}'.", nameof(fqdn));
                }

                ms.WriteByte((byte)raw.Length);
                ms.Write(raw, 0, raw.Length);
            }
        }

        ms.WriteByte(0);
        return ms.ToArray();
    }

    private static bool TrySkipDnsName(ReadOnlySpan<byte> packet, ref int offset)
    {
        int pos = offset;
        int endOffset = -1;
        int hops = 0;

        while (pos < packet.Length)
        {
            byte len = packet[pos];
            if (len == 0)
            {
                pos++;
                offset = endOffset >= 0 ? endOffset : pos;
                return true;
            }

            if ((len & 0xC0) == 0xC0)
            {
                if (pos + 1 >= packet.Length)
                {
                    return false;
                }

                int ptr = ((len & 0x3F) << 8) | packet[pos + 1];
                if (ptr >= packet.Length)
                {
                    return false;
                }

                if (endOffset < 0)
                {
                    endOffset = pos + 2;
                }

                pos = ptr;
                if (++hops > MaxDnsPointerHops)
                {
                    return false;
                }

                continue;
            }

            if ((len & 0xC0) != 0)
            {
                return false;
            }

            pos += 1 + len;
            if (pos > packet.Length)
            {
                return false;
            }
        }

        return false;
    }

    private static ushort ReadU16BigEndian(ReadOnlySpan<byte> buf, int offset) =>
        (ushort)((buf[offset] << 8) | buf[offset + 1]);

    private static uint ReadU32BigEndian(ReadOnlySpan<byte> buf, int offset) =>
        ((uint)buf[offset] << 24) | ((uint)buf[offset + 1] << 16) | ((uint)buf[offset + 2] << 8) | buf[offset + 3];

    private static string? ReadJsonStringOrScalar(JsonElement obj, string propertyName)
    {
        if (!obj.TryGetProperty(propertyName, out JsonElement el))
        {
            return null;
        }

        return el.ValueKind switch
        {
            JsonValueKind.String => el.GetString(),
            JsonValueKind.True => "true",
            JsonValueKind.False => "false",
            JsonValueKind.Number => el.GetRawText(),
            _ => null
        };
    }

    private static int? ReadJsonInt(JsonElement obj, string propertyName)
    {
        if (!obj.TryGetProperty(propertyName, out JsonElement el))
        {
            return null;
        }

        if (el.ValueKind == JsonValueKind.Number && el.TryGetInt32(out int val))
        {
            return val;
        }

        if (el.ValueKind == JsonValueKind.String &&
            int.TryParse(el.GetString(), NumberStyles.Integer, CultureInfo.InvariantCulture, out val))
        {
            return val;
        }

        return null;
    }

    private static bool? ReadJsonBool(JsonElement obj, string propertyName)
    {
        if (!obj.TryGetProperty(propertyName, out JsonElement el))
        {
            return null;
        }

        return el.ValueKind switch
        {
            JsonValueKind.True => true,
            JsonValueKind.False => false,
            JsonValueKind.String when bool.TryParse(el.GetString(), out bool b) => b,
            _ => null
        };
    }

    private static bool IsLowerHex(string s)
    {
        foreach (char c in s)
        {
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')))
            {
                return false;
            }
        }

        return true;
    }

    private static string FormatGroupedFingerprint(string sha256Hex)
    {
        string upper = sha256Hex.Substring(0, 16).ToUpperInvariant();
        return $"{upper.Substring(0, 4)} {upper.Substring(4, 4)} {upper.Substring(8, 4)} {upper.Substring(12, 4)}";
    }

    private static string FormatHostForUri(string host)
    {
        return IPAddress.TryParse(host, out IPAddress? parsed) && parsed.AddressFamily == AddressFamily.InterNetworkV6
            ? $"[{host}]"
            : host;
    }
}
