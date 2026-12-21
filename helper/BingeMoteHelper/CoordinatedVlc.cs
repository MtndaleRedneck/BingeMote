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
        Func<PlaybackLane.Scope, CancellationToken, Task<PlaybackLane.Result>> operation, TimeSpan? budget = null) =>
        PlaybackLane.Run(port, operation, (pending, ct) => Reconcile(port, password, pending, ct), testBudget: budget);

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

    internal sealed record ConfirmedItem(Item Item, string Incarnation);

    internal static async Task<bool> AwaitItem(int port, string password, string intendedKey, Item? previous,
        string? initialIncarnation, CancellationToken ct) =>
        await AwaitConfirmedItem(port, password, intendedKey, previous, initialIncarnation, ct) != null;

    internal static async Task<ConfirmedItem?> AwaitConfirmedItem(int port, string password, string intendedKey, Item? previous,
        string? initialIncarnation, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            var process = Incarnation(port);
            if (process != null && (initialIncarnation == null || process == initialIncarnation))
            {
                var after = await ReadItem(port, password, ct);
                if (after is { Playing: true, Id: not null } && after.Key == intendedKey &&
                    (previous == null || previous.Key != after.Key || previous.Id != after.Id) && Incarnation(port) == process)
                    return new ConfirmedItem(after, process);
            }
            await Task.Delay(90, ct);
        }
        return null;
    }

    private static async Task<bool> Reconcile(int port, string password, PlaybackLane.Pending pending, CancellationToken ct)
    {
        var current = Incarnation(port);
        // Explicit phase proof: only a record that SAYS startup (Phase 1) gets the startup branch.
        // An inherited unbound record (Phase 0, no relay, no identity) can be a crashed legacy play;
        // without startup proof it stays uncertain and the lane stays closed.
        if (pending.Phase == 3)
        {
            // Entry-bound startup record: the listener recorded at admission proves no launch was
            // attempted when the record was written. Settlement: that same listener still answers
            // (any state - the startup had no effect on it), or proven absence. A different
            // listener is never accepted: a relaunch without a durable identity stays uncertain.
            var now = Incarnation(port);
            // The settlement answer must be AUTHENTICATED from the recorded identity itself:
            // a table sample alone proves nothing about who is answering.
            var answer = await VlcRelay.Forward(port, password, new VlcRelay.Checked("status.json", ""), ct);
            if (answer.status == 200 && now != null && now == pending.Incarnation && Incarnation(port) == now) return true;
            return answer.body.Contains("vlc unreachable") && now == null && Process.GetProcessesByName("vlc").Length == 0;
        }
        if (pending.Phase == 1)
        {
            // Startup-phase leftover: observe only, never replay. A bare shell is all a crashed
            // startup could have launched, so settlement needs evidence consistent with that: an
            // answering listener that is observably IDLE (a playing one may be someone else's and
            // stays uncertain), or proven absence (unreachable AND no live vlc process).
            var probe = await VlcRelay.Forward(port, password, new VlcRelay.Checked("status.json", ""), ct);
            var first = Incarnation(port);
            if (pending.Incarnation != null)
            {
                // Bound startup record: settle only when the recorded launched process is itself
                // the answering, observably idle listener. If that process is known dead, its
                // effect is gone and only proven absence settles.
                if (first != null && first == pending.Incarnation)
                {
                    var launched = await ReadItem(port, password, ct);
                    return launched is { Playing: false } && Incarnation(port) == first;
                }
                return first == null && IsKnownDead(pending.Incarnation) &&
                    probe.body.Contains("vlc unreachable") && Process.GetProcessesByName("vlc").Length == 0;
            }
            // An unbound startup record (crash before the launched identity was recorded) is
            // never cleared on an unidentified idle listener: only proven absence settles it.
            if (probe.status == 200 || first != null) return false;
            if (probe.body.Contains("vlc unreachable") && first == null && Process.GetProcessesByName("vlc").Length == 0) return true;
            return false;
        }
        if (pending.Incarnation != null && current != null && current != pending.Incarnation && IsKnownDead(pending.Incarnation))
        {
            var status = await VlcRelay.Forward(port, password, new VlcRelay.Checked("status.json", ""), ct);
            if (status.status == 200 && Incarnation(port) == current) return true;
        }
        if (pending.ExpectedRelay == null || pending.Incarnation == null || current != pending.Incarnation) return false;
        var item = await ReadItem(port, password, ct);
        if (item is not { Playing: true } || item.Key != pending.ExpectedRelay || Incarnation(port) != current) return false;
        if (pending.PreviousKey != null)
        {
            // Library dispatches journal a before-snapshot bound to the verified receiver: settlement
            // requires a fresh transition - an already-playing matching file cannot prove the
            // uncertain new launch. "" is a confirmed-empty baseline, distinct from a missing one.
            return pending.PreviousKey == "" || item.Key != pending.PreviousKey || item.Id != pending.PreviousId;
        }
        // The previously-valid fallback is restricted to positively identified stream records:
        // a relay URL is per-dispatch identity, so the exact relay seen playing on the same
        // incarnation proves that dispatch. Anything else without a snapshot keeps uncertainty.
        return PlaybackLane.IsRelay(pending.ExpectedRelay);
    }

    private const int Ipv4 = 2;
    private const int OwnerPidListener = 3;
    private const uint InsufficientBuffer = 122;

    [DllImport("iphlpapi.dll", ExactSpelling = true)]
    private static extern uint GetExtendedTcpTable(IntPtr table, ref int size, [MarshalAs(UnmanagedType.Bool)] bool order,
        int family, int tableClass, uint reserved);

    // Bind recovery evidence to the actual IPv4 loopback listener, not the first process named VLC.
    // IPv4 and wildcard are included because both products send to 127.0.0.1.
    // Test seam (production default null): when set, replaces the Windows listener-table read.
    internal static Func<int, string?>? IncarnationProbe;

    internal static string? Incarnation(int port)
    {
        if (IncarnationProbe is { } probe) return probe(port);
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

    internal static string ProcessIdentity(Process p) => Identity(p);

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
