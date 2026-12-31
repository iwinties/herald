using System.Globalization;
using System.Net;
using System.Net.Sockets;

namespace Herald.TizenInstaller.Sdb;

/// <summary>
/// Deterministic readiness classification for installing Herald on a Samsung Tizen TV over SDB.
/// </summary>
public enum TvReadinessState
{
    Ready,
    DeveloperModeOff,
    WrongHostIp,
    NeedsRebootOrBlocked,
    UnsupportedTizenVersion,
    Unreachable
}

/// <summary>
/// Actionable diagnostic report produced by <see cref="TvReadinessEvaluator"/>.
/// </summary>
public sealed record TvReadinessReport(
    TvReadinessState State,
    string Summary,
    string? DetectedHostIp,
    string? TvDeveloperIp,
    string? TvPlatformVersion,
    string? RequiredApiVersion,
    IReadOnlyList<string> Instructions);

/// <summary>
/// Pure deterministic classifier turning TV REST (<c>:8001/api/v2/</c>), SDB (<c>:26101</c>),
/// and Herald (<c>:7979/v1/info</c>) probes into actionable remote-control instructions.
/// </summary>
public static class TvReadinessEvaluator
{
    public static TvReadinessReport Evaluate(
        TvRestInfo? restInfo,
        SdbCapabilities? sdbCapabilities,
        HeraldReceiverInfo? heraldInfo,
        IReadOnlyList<string> localIps,
        string? requiredApiVersion = null,
        string? preferredHostIp = null)
    {
        IReadOnlyList<string> safeLocalIps = localIps ?? Array.Empty<string>();
        string? normalizedPreferredIp = string.IsNullOrWhiteSpace(preferredHostIp) ? null : preferredHostIp.Trim();
        string? primaryHostIp = normalizedPreferredIp ?? (safeLocalIps.Count > 0 ? safeLocalIps[0] : null);
        string displayHostIp = primaryHostIp ?? "<this-host-lan-ip>";
        string? tvDevIp = string.IsNullOrWhiteSpace(restInfo?.DeveloperIp) ? null : restInfo!.DeveloperIp!.Trim();
        string? tvPlatformVersion = string.IsNullOrWhiteSpace(sdbCapabilities?.PlatformVersion)
            ? null
            : sdbCapabilities!.PlatformVersion!.Trim();

        // 1. Nothing responded at all.
        if (restInfo is null && sdbCapabilities is null && heraldInfo is null)
        {
            return new TvReadinessReport(
                State: TvReadinessState.Unreachable,
                Summary: "TV did not respond on Samsung REST (:8001), SDB (:26101), or Herald (:7979).",
                DetectedHostIp: primaryHostIp,
                TvDeveloperIp: null,
                TvPlatformVersion: null,
                RequiredApiVersion: requiredApiVersion,
                Instructions: new[]
                {
                    $"Confirm the Samsung TV is powered ON (not in standby) and on the same LAN as {displayHostIp}.",
                    "Verify the TV IP address in TV Settings -> General / Connection -> Network -> Network Status.",
                    "Confirm your router or firewall does not isolate Wi-Fi clients or block TCP ports 8001, 26101, or 7979."
                });
        }

        // 2. SDB connected and returned capabilities.
        if (sdbCapabilities is not null)
        {
            if (!string.IsNullOrWhiteSpace(requiredApiVersion) &&
                !string.IsNullOrWhiteSpace(tvPlatformVersion))
            {
                int? cmp = ComparePlatformVersions(tvPlatformVersion, requiredApiVersion);
                if (cmp.HasValue && cmp.Value < 0)
                {
                    return new TvReadinessReport(
                        State: TvReadinessState.UnsupportedTizenVersion,
                        Summary: $"TV is running Tizen {tvPlatformVersion}, which is below required API version {requiredApiVersion}.",
                        DetectedHostIp: primaryHostIp,
                        TvDeveloperIp: tvDevIp,
                        TvPlatformVersion: tvPlatformVersion,
                        RequiredApiVersion: requiredApiVersion,
                        Instructions: new[]
                        {
                            $"This package requires Tizen {requiredApiVersion} or newer, while this TV reports Tizen {tvPlatformVersion}.",
                            "Open TV Settings -> Support -> Software Update to check whether a newer Tizen OS update is available.",
                            "If no newer Tizen OS version is available for this TV model, this package cannot be installed on it."
                        });
                }
            }

            string heraldNote = heraldInfo is not null
                ? $" Herald {heraldInfo.Version ?? "receiver"} is already running on :7979."
                : string.Empty;
            string versionNote = tvPlatformVersion is not null ? $" (Tizen {tvPlatformVersion})" : string.Empty;
            return new TvReadinessReport(
                State: TvReadinessState.Ready,
                Summary: $"TV is connected over SDB{versionNote} and ready to install Herald.{heraldNote}",
                DetectedHostIp: primaryHostIp,
                TvDeveloperIp: tvDevIp,
                TvPlatformVersion: tvPlatformVersion,
                RequiredApiVersion: requiredApiVersion,
                Instructions: new[]
                {
                    "TV Developer Mode and SDB (:26101) are ready. Proceed to certificate check and installation."
                });
        }

        // 3. SDB did not connect; inspect Samsung REST API metadata when available.
        if (restInfo is not null)
        {
            if (!restInfo.IsDeveloperModeEnabled)
            {
                return new TvReadinessReport(
                    State: TvReadinessState.DeveloperModeOff,
                    Summary: "Samsung TV found, but Developer Mode is OFF.",
                    DetectedHostIp: primaryHostIp,
                    TvDeveloperIp: tvDevIp,
                    TvPlatformVersion: null,
                    RequiredApiVersion: requiredApiVersion,
                    Instructions: new[]
                    {
                        "Press Home on your Samsung remote and open the Apps screen.",
                        "Press 1, 2, 3, 4, 5 on the remote number pad (on Smart Remotes without number keys, press the 123 button first).",
                        "Toggle Developer Mode to ON.",
                        $"Enter Host PC IP: {displayHostIp} and select OK.",
                        "Fully reboot the TV: hold the remote Power button for 5 seconds until the Samsung logo reappears (or unplug power for 10 seconds)."
                    });
            }

            string? matchedLocalIp = normalizedPreferredIp is not null
                ? FindMatchingLocalIp(tvDevIp, new[] { normalizedPreferredIp })
                : FindMatchingLocalIp(tvDevIp, safeLocalIps);
            if (matchedLocalIp is null)
            {
                string currentSetting = tvDevIp ?? "(not set)";
                string? reversedTarget = FindReversedLocalIp(
                    tvDevIp,
                    normalizedPreferredIp is not null ? new[] { normalizedPreferredIp } : safeLocalIps);
                if (reversedTarget is not null)
                {
                    return new TvReadinessReport(
                        State: TvReadinessState.WrongHostIp,
                        Summary: $"Developer Mode is ON, but Host PC IP on the TV is '{currentSetting}', which is '{reversedTarget}' in reverse order (common when the TV menu uses a right-to-left language).",
                        DetectedHostIp: reversedTarget,
                        TvDeveloperIp: tvDevIp,
                        TvPlatformVersion: null,
                        RequiredApiVersion: requiredApiVersion,
                        Instructions: new[]
                        {
                            "Press Home on your Samsung remote and open the Apps screen.",
                            "Enter 1, 2, 3, 4, 5 on the remote to open the Developer Mode dialog.",
                            $"On right-to-left TV menus, the four IP boxes can mirror left-to-right order. Re-enter the Host PC IP so the TV saves {reversedTarget} (enter {FormatIpBoxes(reversedTarget, reversed: true)} if the boxes fill right-to-left, or {FormatIpBoxes(reversedTarget, reversed: false)} left-to-right), then select OK.",
                            "Fully reboot the TV: hold the remote Power button for 5 seconds until the Samsung logo reappears (or unplug power for 10 seconds)."
                        });
                }

                return new TvReadinessReport(
                    State: TvReadinessState.WrongHostIp,
                    Summary: $"Developer Mode is ON, but Host PC IP on the TV is '{currentSetting}' instead of '{displayHostIp}'.",
                    DetectedHostIp: primaryHostIp,
                    TvDeveloperIp: tvDevIp,
                    TvPlatformVersion: null,
                    RequiredApiVersion: requiredApiVersion,
                    Instructions: new[]
                    {
                        "Press Home on your Samsung remote and open the Apps screen.",
                        "Enter 1, 2, 3, 4, 5 on the remote to open the Developer Mode dialog.",
                        $"Change Host PC IP from {currentSetting} to {displayHostIp} and select OK.",
                        "Fully reboot the TV: hold the remote Power button for 5 seconds until the Samsung logo reappears (or unplug power for 10 seconds)."
                    });
            }

            return new TvReadinessReport(
                State: TvReadinessState.NeedsRebootOrBlocked,
                Summary: $"Developer Mode is ON with Host PC IP {matchedLocalIp}, but SDB (TCP :26101) did not respond.",
                DetectedHostIp: matchedLocalIp,
                TvDeveloperIp: tvDevIp,
                TvPlatformVersion: null,
                RequiredApiVersion: requiredApiVersion,
                Instructions: new[]
                {
                    "Fully cold-reboot the TV: hold the remote Power button for 5 seconds until the Samsung logo reappears (a quick standby toggle does not start SDB), or unplug power for 10 seconds.",
                    "Close any other SDB tool connected to this TV (Tizen Studio, VS Code Tizen Extension, or another installer), as Samsung SDB accepts only one active connection.",
                    $"Verify no firewall or VLAN rule blocks TCP port 26101 between {matchedLocalIp} and the TV."
                });
        }

        // 4. Herald receiver responded on :7979, but neither :8001 nor :26101 responded.
        return new TvReadinessReport(
            State: TvReadinessState.NeedsRebootOrBlocked,
            Summary: "Herald receiver is running on :7979, but Samsung REST (:8001) and SDB (:26101) did not respond.",
            DetectedHostIp: primaryHostIp,
            TvDeveloperIp: null,
            TvPlatformVersion: null,
            RequiredApiVersion: requiredApiVersion,
            Instructions: new[]
            {
                "On the TV, open Apps -> press 1, 2, 3, 4, 5 -> verify Developer Mode is ON.",
                $"Confirm Host PC IP is set to {displayHostIp}, then cold-reboot the TV (hold Power 5 seconds).",
                $"Confirm TCP port 26101 is reachable from {displayHostIp}."
            });
    }

    public static bool MatchesAnyLocalIp(string? developerIp, IReadOnlyList<string>? localIps)
    {
        return FindMatchingLocalIp(developerIp, localIps) is not null;
    }

    /// <summary>
    /// Reverses the four octets of a dotted IPv4 address (e.g., <c>192.0.2.50</c> -&gt; <c>50.2.0.192</c>).
    /// </summary>
    public static bool TryReverseIpv4(string? ip, out string reversed)
    {
        reversed = string.Empty;
        if (!TryParseStrictIpv4(ip, out byte[] bytes))
        {
            return false;
        }

        reversed = new IPAddress(new[] { bytes[3], bytes[2], bytes[1], bytes[0] }).ToString();
        return true;
    }

    /// <summary>
    /// Returns <see langword="true"/> when <paramref name="tvDeveloperIp"/> is the exact reversed-octet IPv4 form
    /// of <paramref name="expectedHostIp"/> and the address is not palindromic (e.g., <c>10.1.1.10</c>).
    /// </summary>
    public static bool IsReversedIpv4(string? tvDeveloperIp, string? expectedHostIp)
    {
        if (!TryParseStrictIpv4(tvDeveloperIp, out byte[] tvBytes) ||
            !TryParseStrictIpv4(expectedHostIp, out byte[] expBytes))
        {
            return false;
        }

        bool isExactMatch =
            tvBytes[0] == expBytes[0] &&
            tvBytes[1] == expBytes[1] &&
            tvBytes[2] == expBytes[2] &&
            tvBytes[3] == expBytes[3];
        if (isExactMatch)
        {
            return false;
        }

        return tvBytes[0] == expBytes[3] &&
               tvBytes[1] == expBytes[2] &&
               tvBytes[2] == expBytes[1] &&
               tvBytes[3] == expBytes[0];
    }

    /// <summary>
    /// Formats an IPv4 address as four TV dialog boxes isolated left-to-right with Unicode LRI/PDI
    /// (<c>U+2066</c> / <c>U+2069</c>) so RTL UIs do not reorder the octets.
    /// </summary>
    public static string FormatIpBoxes(string ip, bool reversed = false)
    {
        if (!TryParseStrictIpv4(ip, out byte[] bytes))
        {
            return ip;
        }

        string formatted = reversed
            ? $"{bytes[3]} | {bytes[2]} | {bytes[1]} | {bytes[0]}"
            : $"{bytes[0]} | {bytes[1]} | {bytes[2]} | {bytes[3]}";
        return $"\u2066{formatted}\u2069";
    }

    private static string? FindReversedLocalIp(string? developerIp, IReadOnlyList<string>? localIps)
    {
        if (string.IsNullOrWhiteSpace(developerIp) || localIps is null || localIps.Count == 0)
        {
            return null;
        }

        foreach (string candidate in localIps)
        {
            if (IsReversedIpv4(developerIp, candidate) && TryParseStrictIpv4(candidate, out byte[] bytes))
            {
                return new IPAddress(bytes).ToString();
            }
        }

        return null;
    }

    private static bool TryParseStrictIpv4(string? raw, out byte[] bytes)
    {
        bytes = Array.Empty<byte>();
        if (string.IsNullOrWhiteSpace(raw))
        {
            return false;
        }

        string trimmed = raw.Trim();
        string[] parts = trimmed.Split('.');
        if (parts.Length != 4)
        {
            return false;
        }

        byte[] parsed = new byte[4];
        for (int i = 0; i < 4; i++)
        {
            if (!byte.TryParse(parts[i], NumberStyles.None, CultureInfo.InvariantCulture, out byte octet))
            {
                return false;
            }

            parsed[i] = octet;
        }

        bytes = parsed;
        return true;
    }

    public static string? FindMatchingLocalIp(string? developerIp, IReadOnlyList<string>? localIps)
    {
        if (string.IsNullOrWhiteSpace(developerIp) || localIps is null || localIps.Count == 0)
        {
            return null;
        }

        string trimmedDev = developerIp.Trim();
        IPAddress? parsedDev = IPAddress.TryParse(trimmedDev, out IPAddress? d) && d.AddressFamily == AddressFamily.InterNetwork
            ? d
            : null;

        foreach (string candidate in localIps)
        {
            if (string.IsNullOrWhiteSpace(candidate))
            {
                continue;
            }

            string trimmedCand = candidate.Trim();
            if (parsedDev is not null &&
                IPAddress.TryParse(trimmedCand, out IPAddress? parsedCand) &&
                parsedCand.AddressFamily == AddressFamily.InterNetwork)
            {
                if (parsedDev.Equals(parsedCand))
                {
                    return parsedCand.ToString();
                }
            }
            else if (string.Equals(trimmedDev, trimmedCand, StringComparison.OrdinalIgnoreCase))
            {
                return trimmedCand;
            }
        }

        return null;
    }

    /// <summary>
    /// Compares two numeric dotted Tizen platform versions (e.g. <c>"9.0"</c> vs <c>"8.0"</c>).
    /// Returns <see langword="null"/> if either input cannot be parsed as a numeric version.
    /// </summary>
    public static int? ComparePlatformVersions(string? actualVersion, string? requiredVersion)
    {
        if (!TryParseNumericVersion(actualVersion, out int[] actual) ||
            !TryParseNumericVersion(requiredVersion, out int[] required))
        {
            return null;
        }

        int maxLen = Math.Max(actual.Length, required.Length);
        for (int i = 0; i < maxLen; i++)
        {
            int a = i < actual.Length ? actual[i] : 0;
            int r = i < required.Length ? required[i] : 0;
            if (a != r)
            {
                return a.CompareTo(r);
            }
        }

        return 0;
    }

    /// <summary>
    /// Normalizes supported Tizen platform version tokens (e.g. <c>"5.5"</c>, <c>"4.0.1"</c>,
    /// <c>"tizen_5.5"</c>, <c>"tizen-5.5"</c>) into a dotted numeric version string.
    /// Returns <see langword="false"/> for prose or malformed values.
    /// </summary>
    public static bool TryNormalizeTizenPlatformVersion(string? raw, out string normalized)
    {
        normalized = string.Empty;
        if (string.IsNullOrWhiteSpace(raw) || raw.Length > 32)
        {
            return false;
        }

        string token = raw.Trim();
        if (token.StartsWith("tizen_", StringComparison.OrdinalIgnoreCase) ||
            token.StartsWith("tizen-", StringComparison.OrdinalIgnoreCase))
        {
            token = token.Substring(6);
        }

        if (token.Length == 0)
        {
            return false;
        }

        string[] segments = token.Split('.');
        if (segments.Length == 0 || segments.Length > 4)
        {
            return false;
        }

        for (int i = 0; i < segments.Length; i++)
        {
            if (segments[i].Length == 0 ||
                !int.TryParse(segments[i], NumberStyles.None, CultureInfo.InvariantCulture, out _))
            {
                return false;
            }
        }

        normalized = string.Join(".", segments);
        return true;
    }

    private static bool TryParseNumericVersion(string? raw, out int[] parts)
    {
        parts = Array.Empty<int>();
        if (!TryNormalizeTizenPlatformVersion(raw, out string normalized))
        {
            return false;
        }

        string[] segments = normalized.Split('.');
        int[] parsed = new int[segments.Length];
        for (int i = 0; i < segments.Length; i++)
        {
            if (!int.TryParse(segments[i], NumberStyles.None, CultureInfo.InvariantCulture, out int n))
            {
                return false;
            }

            parsed[i] = n;
        }

        parts = parsed;
        return true;
    }
}
