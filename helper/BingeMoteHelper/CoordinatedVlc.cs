using BingeMoteHelper;
using System.Diagnostics;
using System.Globalization;
using System.Net;
using System.Runtime.InteropServices;
using System.Text.Json;
using PlaybackCoordination;

// Keep this adapter identical in both helpers apart from the VlcRelay namespace import.
internal static class CoordinatedVlc
{
    internal static Task<PlaybackLane.Result> Run(int port, string password,
        Func<PlaybackLane.Scope, CancellationToken, Task<PlaybackLane.Result>> operation) =>
        PlaybackLane.Run(port, operation, (pending, ct) => Reconcile(port, password, pending, ct));

    internal static PlaybackLane.Result NotSent(int status, string body) => new(status, body, true);
    internal static PlaybackLane.Result FromVlc((int status, string body) response, bool acknowledged) =>
        new(response.status, response.body, acknowledged);
    internal static PlaybackLane.Result FromSubtitle((int status, string body) response)
    {
        using var json = JsonDocument.Parse(response.body);
        return FromVlc(response, response.status == 200 || (json.RootElement.TryGetProperty("unknown", out var unknown) && unknown.ValueKind == JsonValueKind.False));
    }

    internal sealed record Item(string Key, long? Id, bool Playing);

    internal static async Task<Item?> ReadItem(int port, string password, CancellationToken ct)
    {
        var playlist = await VlcRelay.Forward(port, password, new VlcRelay.Checked("playlist.json", ""), ct);
        if (playlist.status != 200) return null;
        var status = await VlcRelay.Forward(port, password, new VlcRelay.Checked("status.json", ""), ct);
        if (status.status != 200) return null;
        try
        {
            using var p = JsonDocument.Parse(playlist.body);
            using var s = JsonDocument.Parse(status.body);
            if (!s.RootElement.TryGetProperty("state", out var state)) return null;
            if (state.GetString() == "stopped") return new("", null, false);
            if (state.GetString() is not ("playing" or "paused")) return null;
            if (!p.RootElement.TryGetProperty("uri", out var uri)) return null;
            if (!p.RootElement.TryGetProperty("itemId", out var id) || !id.TryGetInt64(out var itemId) ||
                !s.RootElement.TryGetProperty("currentplid", out var sid) || !sid.TryGetInt64(out var statusId) || itemId != statusId) return null;
            return new(uri.GetString() ?? "", itemId, true);
        }
        catch (Exception ex) when (ex is JsonException or InvalidOperationException) { return null; }
    }

    internal static async Task<bool> AwaitItem(int port, string password, string intendedKey, Item? previous,
        string? initialIncarnation, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            var process = Incarnation(port);
            if (process != null && (initialIncarnation == null || process == initialIncarnation))
            {
                var after = await ReadItem(port, password, ct);
                if (after is { Playing: true } && after.Key == intendedKey &&
                    (previous == null || previous.Key != after.Key || previous.Id != after.Id) && Incarnation(port) == process) return true;
            }
            await Task.Delay(90, ct);
        }
        return false;
    }

    private static async Task<bool> Reconcile(int port, string password, PlaybackLane.Pending pending, CancellationToken ct)
    {
        var current = Incarnation(port);
        if (pending.Incarnation != null && current != null && current != pending.Incarnation && IsKnownDead(pending.Incarnation))
        {
            var status = await VlcRelay.Forward(port, password, new VlcRelay.Checked("status.json", ""), ct);
            if (status.status == 200 && Incarnation(port) == current) return true;
        }
        if (pending.ExpectedRelay == null || pending.Incarnation == null || current != pending.Incarnation) return false;
        var item = await ReadItem(port, password, ct);
        return item is { Playing: true } && item.Key == pending.ExpectedRelay && Incarnation(port) == current;
    }

    private const int Ipv4 = 2;
    private const int OwnerPidListener = 3;
    private const uint InsufficientBuffer = 122;

    [DllImport("iphlpapi.dll", ExactSpelling = true)]
    private static extern uint GetExtendedTcpTable(IntPtr table, ref int size, [MarshalAs(UnmanagedType.Bool)] bool order,
        int family, int tableClass, uint reserved);

    // Bind recovery evidence to the actual IPv4 loopback listener, not the first process named VLC.
    // IPv4 and wildcard are included because both products send to 127.0.0.1.
    internal static string? Incarnation(int port)
    {
        if (!OperatingSystem.IsWindows()) return null;
        int size = 0;
        if (GetExtendedTcpTable(IntPtr.Zero, ref size, false, Ipv4, OwnerPidListener, 0) != InsufficientBuffer) return null;
        for (int attempt = 0; attempt < 2 && size is >= 4 and <= 2_000_000; attempt++)
        {
            var bytes = size;
            var buffer = Marshal.AllocHGlobal(bytes);
            try
            {
                var result = GetExtendedTcpTable(buffer, ref size, false, Ipv4, OwnerPidListener, 0);
                if (result == InsufficientBuffer) continue;
                if (result != 0) return null;
                int count = Marshal.ReadInt32(buffer);
                const int rowSize = 24; // state, IPv4, local port, remote IPv4, remote port, PID
                if (count < 0 || count > (bytes - 4) / rowSize) return null;
                var loopback = new HashSet<int>();
                var wildcard = new HashSet<int>();
                for (int i = 0; i < count; i++)
                {
                    var offset = 4 + i * rowSize;
                    int address = Marshal.ReadInt32(buffer, offset + 4);
                    int localPort = (ushort)IPAddress.NetworkToHostOrder((short)Marshal.ReadInt32(buffer, offset + 8));
                    if (localPort != port) continue;
                    int pid = Marshal.ReadInt32(buffer, offset + 20);
                    if (address == 0x0100007f) loopback.Add(pid);
                    else if (address == 0) wildcard.Add(pid);
                }
                var selected = loopback.Count != 0 ? loopback : wildcard;
                if (selected.Count != 1) return null;
                using var writer = Process.GetProcessById(selected.Single());
                using var own = Process.GetCurrentProcess();
                return writer.SessionId == own.SessionId && writer.ProcessName.Equals("vlc", StringComparison.OrdinalIgnoreCase)
                    ? Identity(writer) : null;
            }
            catch (Exception ex) when (ex is ArgumentException or InvalidOperationException or System.ComponentModel.Win32Exception) { return null; }
            finally { Marshal.FreeHGlobal(buffer); }
        }
        return null;
    }

    private static string Identity(Process p) =>
        p.Id.ToString(CultureInfo.InvariantCulture) + ":" + p.StartTime.ToUniversalTime().Ticks.ToString(CultureInfo.InvariantCulture);

    private static bool IsKnownDead(string identity)
    {
        if (!int.TryParse(identity.AsSpan(0, identity.IndexOf(':')), NumberStyles.None, CultureInfo.InvariantCulture, out int pid)) return false;
        try
        {
            using var old = Process.GetProcessById(pid);
            return old.HasExited || Identity(old) != identity;
        }
        catch (ArgumentException) { return true; }
        catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception) { return false; }
    }
}
