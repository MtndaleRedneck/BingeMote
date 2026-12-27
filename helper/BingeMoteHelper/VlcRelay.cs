using System.Collections.Concurrent;
using System.Net;
using PlaybackCoordination;
using System.Net.Http;
using System.Net.Security;
using System.Net.Sockets;
using System.Security;
using System.Security.AccessControl;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace BingeMoteHelper;

/// <summary>
/// Phone-to-VLC control without VLC's plain-HTTP port on the network. The phone sends a small, validated
/// request over the helper's pinned TLS connection; the helper forwards it to VLC on 127.0.0.1 with the
/// VLC password it already holds. The password never goes to the phone. Only the requests the app really
/// sends are forwarded (allow-list); anything else is refused.
/// </summary>
internal static class VlcRelay
{
    private static readonly string[] VideoExt = { ".mkv", ".mp4", ".m4v", ".avi", ".mov", ".wmv", ".ts", ".mpg", ".mpeg", ".webm", ".flv", ".m2ts" };
    private static readonly Regex SeekVal = new(@"^[+-]?[0-9]{1,9}[smh]?$", RegexOptions.CultureInvariant);
    private static readonly Regex IntVal = new(@"^-?[0-9]{1,6}$", RegexOptions.CultureInvariant);

    internal sealed record Checked(string Page, string Query);

    /// <summary>Validate one relayed VLC request. Returns null and a reason when it is not on the allow-list.
    /// The returned query is rebuilt from the parsed, checked values, never copied from the caller.</summary>
    internal static Checked? Validate(string? page, string? rawQuery, out string reason)
    {
        reason = "";
        rawQuery ??= "";
        if (rawQuery.Length > 9000 || rawQuery.Any(char.IsControl)) { reason = "bad query"; return null; }
        var pairs = new List<KeyValuePair<string, string>>();
        if (rawQuery.Length > 0)
        {
            foreach (var part in rawQuery.Split('&'))
            {
                var eq = part.IndexOf('=');
                if (eq <= 0) { reason = "bad query"; return null; }
                string k, v;
                try
                {
                    k = Uri.UnescapeDataString(part[..eq].Replace('+', ' '));
                    v = Uri.UnescapeDataString(part[(eq + 1)..].Replace('+', ' '));
                }
                catch { reason = "bad query"; return null; }
                if (v.Any(char.IsControl)) { reason = "bad query"; return null; }
                pairs.Add(new(k, v));
            }
        }
        if (pairs.Select(p => p.Key).Distinct().Count() != pairs.Count) { reason = "duplicate key"; return null; }
        string? Get(string key) => pairs.FirstOrDefault(p => p.Key == key).Value;

        if (page == "browse.json")
        {
            if (pairs.Count != 1 || (pairs[0].Key != "dir" && pairs[0].Key != "uri") || pairs[0].Value.Length > 4096)
            { reason = "browse not allowed"; return null; }
            // A network or other URI scheme would make the PC reach out for the phone: only local file:/// URIs or plain paths.
            var bv = pairs[0].Value;
            if (bv.StartsWith(@"\\", StringComparison.Ordinal) || bv.StartsWith("//", StringComparison.Ordinal)
                || bv.StartsWith("file:///\\", StringComparison.OrdinalIgnoreCase) || bv.StartsWith("file:////", StringComparison.OrdinalIgnoreCase)
                || bv.StartsWith("file:///%5c", StringComparison.OrdinalIgnoreCase) || bv.StartsWith("file:///%2f", StringComparison.OrdinalIgnoreCase)
                || (pairs[0].Key == "uri" ? !bv.StartsWith("file:///", StringComparison.OrdinalIgnoreCase) : bv.Contains("://")))
            { reason = "browse target not allowed"; return null; }
            return new Checked("browse.json", pairs[0].Key + "=" + Uri.EscapeDataString(pairs[0].Value));
        }
        if (page == "playlist.json")
        {
            // Only the plain read, no parameters. The answer is filtered down to the playing item's
            // uri in Forward before it leaves the PC, so the playlist and library never cross.
            if (pairs.Count != 0) { reason = "playlist not allowed"; return null; }
            return new Checked("playlist.json", "");
        }
        if (page != "status.json") { reason = "page not allowed"; return null; }
        if (pairs.Count == 0) return new Checked("status.json", "");
        var cmd = Get("command");
        if (cmd == null) { reason = "no command"; return null; }
        switch (cmd)
        {
            case "pl_pause":
            case "fullscreen":
                if (pairs.Count != 1) { reason = "extra parameters"; return null; }
                return new Checked("status.json", "command=" + cmd);
            case "seek":
                if (pairs.Count != 2 || Get("val") is not { } sv || !SeekVal.IsMatch(sv)) { reason = "bad seek"; return null; }
                return new Checked("status.json", "command=seek&val=" + Uri.EscapeDataString(sv));
            case "volume":
            case "subtitle_track":
                if (pairs.Count != 2 || Get("val") is not { } iv || !IntVal.IsMatch(iv)) { reason = "bad value"; return null; }
                return new Checked("status.json", "command=" + cmd + "&val=" + iv);
            case "in_play":
                // Only a local video file; a phone stream goes through /vlc/play-stream instead.
                if (pairs.Count != 2 || Get("input") is not { } input || !IsLocalVideoUri(input)) { reason = "bad input"; return null; }
                return new Checked("status.json", "command=in_play&input=" + Uri.EscapeDataString(input));
            default:
                reason = "command not allowed"; return null;
        }
    }

    internal static bool IsLocalVideoUri(string s)
    {
        if (s.Length > 8192 || s.Any(char.IsControl)) return false;
        if (!Uri.TryCreate(s, UriKind.Absolute, out var u) || !u.IsFile || u.Host.Length != 0 || u.IsUnc) return false;
        // file:///\\host\share style tricks: never a network path (VLC would reach out and could leak the PC's Windows login).
        if (u.LocalPath.StartsWith(@"\\", StringComparison.Ordinal) || u.LocalPath.StartsWith("//", StringComparison.Ordinal)) return false;
        if (u.Query.Length != 0 || u.Fragment.Length != 0) return false;
        return VideoExt.Contains(Path.GetExtension(u.LocalPath).ToLowerInvariant());
    }

    private static readonly HttpClient Vlc = new(new SocketsHttpHandler { AllowAutoRedirect = false, UseProxy = false, UseCookies = false })
    { Timeout = TimeSpan.FromSeconds(5) };

    /// <summary>One cheap loopback auth probe: does the running VLC accept this password? Used by the
    /// setup-status attestation so the phone never has to guess why a verify failed. Never throws:
    /// 0 = VLC unreachable/timeout, otherwise VLC's HTTP status (200 ok, 401 refused).</summary>
    internal static async Task<int> ProbeAuth(int port, string password)
    {
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, $"http://127.0.0.1:{port}/requests/status.json");
            req.Headers.Authorization = new("Basic", Convert.ToBase64String(Encoding.UTF8.GetBytes(":" + password)));
            using var cts = new CancellationTokenSource(TimeSpan.FromMilliseconds(1500));
            using var resp = await Vlc.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, cts.Token);
            return (int)resp.StatusCode;
        }
        catch { return 0; }
    }

    /// <summary>Send a validated request to VLC on loopback. Never throws: 502 = VLC not reachable or
    /// refused, 504 = VLC did not answer in time. VLC's own 401 is reported as 422 (never 502, so the
    /// phone can run its one adopt-heal; never 401/403, so the phone does not think its helper token
    /// died).</summary>
    internal static async Task<(int status, string body)> Forward(int port, string password, Checked c, CancellationToken cancellation = default, Action? acknowledged = null)
    {
        try
        {
            var url = $"http://127.0.0.1:{port}/requests/{c.Page}" + (c.Query.Length > 0 ? "?" + c.Query : "");
            using var req = new HttpRequestMessage(HttpMethod.Get, url);
            if (c.Query.StartsWith("command=", StringComparison.Ordinal))
            {
                // VLC's API uses GET for writes. Non-null zero-length content (no Expect) prevents
                // .NET HTTP/1.1 from retrying a bodyless request when the response ends at EOF.
                req.Version = HttpVersion.Version11;
                req.VersionPolicy = HttpVersionPolicy.RequestVersionExact;
                req.Content = new ByteArrayContent([]);
                req.Headers.ExpectContinue = false;
            }
            req.Headers.Authorization = new("Basic", Convert.ToBase64String(Encoding.UTF8.GetBytes(":" + password)));
            using var resp = await Vlc.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, cancellation);
            if (resp.StatusCode == HttpStatusCode.Unauthorized)
            {
                acknowledged?.Invoke(); // VLC refused before dispatch.
                return AuthRefusal;
            }
            if (resp.IsSuccessStatusCode) acknowledged?.Invoke(); // VLC answered, even if draining its body fails.
            if (!resp.IsSuccessStatusCode) return (502, "{\"error\":\"vlc error\",\"code\":" + (int)resp.StatusCode + "}");
            await using var stream = await resp.Content.ReadAsStreamAsync(cancellation);
            using var buf = new MemoryStream();
            var chunk = new byte[8192];
            while (true)
            {
                var n = await stream.ReadAsync(chunk.AsMemory(), cancellation);
                if (n == 0) break;
                if (buf.Length + n > 2 * 1024 * 1024) return (502, "{\"error\":\"vlc answer too large\"}");
                buf.Write(chunk, 0, n);
            }
            var body = Encoding.UTF8.GetString(buf.ToArray());
            if (c.Page == "playlist.json")
            {
                var filtered = FilterCurrentUri(body, password, includeItemId: true);
                if (filtered == null) return (502, "{\"error\":\"bad playlist\"}");
                return (200, filtered);
            }
            return (200, body);
        }
        catch (TaskCanceledException) { return (504, "{\"error\":\"vlc timeout\"}"); }
        catch (Exception) { return Unreachable; }
    }

    /// <summary>The only uri shape the phone may read back: the helper's own loopback relay id
    /// for a phone-served stream. Anything else (a local file path, a network URL carrying a
    /// login or token) is none of the phone's business.</summary>
    private static readonly Regex RelayShape = new(@"^https?://127\.0\.0\.1:[0-9]{1,5}/m/[0-9a-f]{32}$", RegexOptions.CultureInvariant);

    /// <summary>Reduce VLC's playlist answer to the one fact the phone needs: a stable key for the
    /// playing item. The full tree would spill every playlist and library entry, and even the one
    /// uri can carry a file path or a network URL with credentials, so only the relay-shaped uri
    /// crosses as-is; anything else becomes an HMAC keyed by the VLC password (which never leaves
    /// the PC), stable per uri so the phone can key its per-video state on it. {} when nothing is
    /// flagged current. JsonDocument's MaxDepth keeps a hostile body from nesting without bound,
    /// which also bounds the walk below. Deterministic: first current in document order. Returns
    /// null when the body is not usable JSON.</summary>
    internal static string? FilterCurrentUri(string body, string key, bool includeItemId = false)
    {
        try
        {
            using var doc = JsonDocument.Parse(body, new JsonDocumentOptions { MaxDepth = 32 });
            var current = FindCurrent(doc.RootElement);
            if (current is not { } item) return "{}";
            var uri = item.Uri;
            if (!RelayShape.IsMatch(uri))
            {
                using var h = new HMACSHA256(Encoding.UTF8.GetBytes(key));
                uri = "hmac256:" + Convert.ToHexString(h.ComputeHash(Encoding.UTF8.GetBytes(ComparableInput(uri))))[..32].ToLowerInvariant();
            }
            return includeItemId && item.Id.HasValue
                ? JsonSerializer.Serialize(new { uri, itemId = item.Id.Value })
                : "{\"uri\":" + JsonSerializer.Serialize(uri) + "}";
        }
        catch { return null; }
    }


    // Pair-specific data is only added on the authenticated route; the existing filtered
    // playlist and the VLC forwarder do not disclose another pairing's title or credentials.
    internal static (int status, string body) AnnotatePlaylist((int status, string body) result, int port, string token)
    {
        if (result.status != 200) return result;
        using var parsed = JsonDocument.Parse(result.body);
        if (!parsed.RootElement.TryGetProperty("uri", out var input) || input.GetString() is not string uri) return result;
        var ownership = MediaRelay.ObserveOwnership(uri, port, token);
        if (ownership.ProbeUnavailable) return result; // presentation remains unknown, not a failed VLC read
        var (own, title) = (ownership.Own, ownership.Title);
        var itemId = parsed.RootElement.TryGetProperty("itemId", out var id) && id.TryGetInt64(out var n) ? (long?)n : null;
        return own == null ? result : (200, own == true
            ? JsonSerializer.Serialize(new { uri, itemId, own = true, title })
            : JsonSerializer.Serialize(new { uri, itemId, own = false }));
    }

    internal static bool IsItemMutation(Checked c) => c.Page == "status.json" && c.Query.Length != 0 &&
        !c.Query.StartsWith("command=in_play&", StringComparison.Ordinal) &&
        !c.Query.StartsWith("command=volume&", StringComparison.Ordinal); // device-wide VLC mixer

    /// <summary>Nothing answered on VLC's port: VLC is closed.</summary>
    internal static readonly (int status, string body) Unreachable = (502, "{\"error\":\"vlc unreachable\"}");

    private static readonly (int status, string body) AuthRefusal = (422, "{\"error\":\"vlc rejected the password\"}");

    private static readonly (int status, string body) OwnershipUnavailable =
        (503, "{\"error\":\"playback ownership temporarily unavailable\"}");

    internal static string? TapStamp(string? incarnation, string itemKey, long itemId)
    {
        if (incarnation == null || string.IsNullOrEmpty(itemKey) || itemId < 0) return null;
        // Opaque wire value: process facts and redacted media keys never leave this helper.
        return Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(
            incarnation + "\n" + itemId.ToString(System.Globalization.CultureInfo.InvariantCulture) + "\n" + itemKey))).ToLowerInvariant();
    }

    internal static bool IsTapStamp(string? value) => value is { Length: 64 } && value.All(c => c is >= '0' and <= '9' or >= 'a' and <= 'f');
    internal static bool IsRelayRouteAllowed(string path, Checked command) => (path == "/vlc/item-control") == IsItemMutation(command);

    internal static async Task<(int status, string body)> HandleAuthenticatedRelay(
        int port, string password, string token, Checked command, Func<string, bool>? markerProbe = null,
        string? expectedTapStamp = null, string? pauseIntent = null)
    {
        var isStart = command.Page == "status.json" && command.Query.StartsWith("command=in_play&", StringComparison.Ordinal);
        if (isStart || IsItemMutation(command))
        {
            var coordinated = await CoordinatedVlc.Run(port, password, async (scope, ct) =>
            {
                var observedIncarnation = CoordinatedVlc.Incarnation(port);
                if (observedIncarnation == null) return PlaybackLane.Unavailable;
                if (!isStart)
                {
                    if (!IsTapStamp(expectedTapStamp))
                        return CoordinatedVlc.NotSent(409, "{\"error\":\"playback item required\"}");
                    if ((command.Query == "command=pl_pause" && pauseIntent is not ("pause" or "resume")) ||
                        (command.Query != "command=pl_pause" && pauseIntent != null))
                        return CoordinatedVlc.NotSent(400, "{\"error\":\"invalid playback intent\"}");
                    var failure = await CheckCurrentMutation(port, password, token, markerProbe, ct,
                        state =>
                        {
                            if (command.Query == "command=pl_pause")
                                command = SafePauseAtState(pauseIntent == "pause" ? "playing" : "paused");
                        }, expectedTapStamp, observedIncarnation);
                    if (failure is { } refused) return CoordinatedVlc.NotSent(refused.status, refused.body);
                }
                if (isStart)
                {
                    var input = Uri.UnescapeDataString(command.Query["command=in_play&input=".Length..]);
                    return await DispatchStart(scope, port, password, command, input, isRelay: false, ct);
                }
                return await DispatchPlayback(scope, port, password, command, observedIncarnation: observedIncarnation,
                    beforeSend: deadline => CheckCurrentMutation(port, password, token, markerProbe,
                        cancellation: deadline, expectedTapStamp: expectedTapStamp, observedIncarnation: observedIncarnation));
            });
            return (coordinated.Status, coordinated.Body);
        }
        var observed = command.Page == "playlist.json" ? CoordinatedVlc.Incarnation(port) : null;
        var result = await Forward(port, password, command);
        if (command.Page != "playlist.json") return result;
        var annotated = AnnotatePlaylist(result, port, token);
        if (annotated.status != 200 || observed == null || observed != CoordinatedVlc.Incarnation(port)) return annotated;
        var body = System.Text.Json.Nodes.JsonNode.Parse(annotated.body) as System.Text.Json.Nodes.JsonObject;
        var uri = body?["uri"]?.GetValue<string>();
        var id = body?["itemId"]?.GetValue<long>();
        if (body == null || uri == null || id == null || TapStamp(observed, uri, id.Value) is not { } stamp) return annotated;
        body["tapStamp"] = stamp;
        return (200, body.ToJsonString());
    }

    internal static Checked SafePauseAtState(string verifiedState) => verifiedState switch
    {
        "playing" => new("status.json", "command=pl_forcepause"),
        "paused" => new("status.json", "command=pl_forceresume"),
        _ => throw new ArgumentException("Pause requires an active playback state.", nameof(verifiedState))
    };

    internal static Task<PlaybackLane.Result> DispatchPlayback(PlaybackLane.Scope scope,
        int port, string password, Checked checkedCommand, string? expectedRelay = null, string? observedIncarnation = null, Func<CancellationToken, Task<(int status, string body)?>>? beforeSend = null) =>
        DispatchChecked(scope, port, password, checkedCommand, expectedRelay, observedIncarnation, beforeSend);

    private static Task<PlaybackLane.Result> DispatchChecked(PlaybackLane.Scope scope,
        int port, string password, Checked command, string? expectedRelay, string? observedIncarnation, Func<CancellationToken, Task<(int status, string body)?>>? beforeSend = null)
    {
        var incarnation = observedIncarnation ?? CoordinatedVlc.Incarnation(port);
        if (incarnation == null || CoordinatedVlc.Incarnation(port) != incarnation) return Task.FromResult(PlaybackLane.Unavailable);
        return scope.Dispatch(incarnation, expectedRelay, async ct =>
        {
            if (CoordinatedVlc.Incarnation(port) != incarnation) return CoordinatedVlc.NotSent(503, "{\"error\":\"VLC process changed\"}");
            if (beforeSend != null && await beforeSend(ct) is { } refused)
                return CoordinatedVlc.NotSent(refused.status, refused.body);
            if (ct.IsCancellationRequested || CoordinatedVlc.Incarnation(port) != incarnation) return CoordinatedVlc.NotSent(503, "{\"error\":\"dispatch expired or VLC process changed\"}");
            bool acknowledged = false;
            var answer = await Forward(port, password, command, ct, () => acknowledged = true);
            return CoordinatedVlc.FromVlc(answer, acknowledged);
        });
    }

    private static string ComparableInput(string input)
    {
        if (Uri.TryCreate(input, UriKind.Absolute, out var uri) && uri.IsFile && uri.Host.Length == 0 &&
            !uri.IsUnc && uri.Query.Length == 0 && uri.Fragment.Length == 0)
            return uri.AbsoluteUri; // canonical escape form; do not equate path case or a different path
        return input;
    }

    internal static string? ItemKey(string input, string password)
    {
        var filter = FilterCurrentUri(JsonSerializer.Serialize(new { current = "current", uri = input }), password);
        if (filter == null) return null;
        using var doc = JsonDocument.Parse(filter);
        return doc.RootElement.TryGetProperty("uri", out var key) ? key.GetString() : null;
    }

    internal static async Task<PlaybackLane.Result> DispatchStart(PlaybackLane.Scope scope, int port,
        string password, Checked command, string input, bool isRelay, CancellationToken deadline)
    {
        var incarnation = CoordinatedVlc.Incarnation(port);
        var key = ItemKey(input, password);
        if (incarnation == null || key == null) return PlaybackLane.Unavailable;
        var before = await CoordinatedVlc.ReadItem(port, password, deadline);
        if (before == null) return PlaybackLane.Unavailable;
        return await scope.Dispatch(incarnation, isRelay ? input : null, async ct =>
        {
            if (CoordinatedVlc.Incarnation(port) != incarnation) return CoordinatedVlc.NotSent(503, "{\"error\":\"VLC process changed\"}");
            if (ct.IsCancellationRequested || CoordinatedVlc.Incarnation(port) != incarnation) return CoordinatedVlc.NotSent(503, "{\"error\":\"dispatch expired or VLC process changed\"}");
            bool acknowledged = false;
            var answer = await Forward(port, password, command, ct, () => acknowledged = true);
            if (answer == AuthRefusal) return CoordinatedVlc.FromVlc(answer, true);
            if (answer.status != 200 || !acknowledged) return CoordinatedVlc.FromVlc(answer, false);
            var confirmed = await CoordinatedVlc.AwaitConfirmedItem(port, password, key, before, incarnation, ct);
            if (confirmed?.Item.Id is not long itemId) return PlaybackLane.Unavailable;
            // Return identity from the exact confirmation, not the earlier raw VLC reply or a second playlist read.
            var accepted = CoordinatedVlc.FromVlc(answer, true);
            return isRelay ? accepted with { HostedPlaybackId = TapStamp(confirmed.Incarnation, confirmed.Item.Key, itemId) } : accepted;
        });
    }

    // Null permits this operation. No stale positive result can authorize a later tap.
    // Bound both reads with one budget; retry the observation, never the command.
    internal static async Task<(int status, string body)?> CheckCurrentMutation(
        int port, string password, string token, Func<string, bool>? markerProbe = null, CancellationToken cancellation = default,
        Action<string>? confirmedState = null, string? expectedTapStamp = null, string? observedIncarnation = null)
    {
        using var budget = CancellationTokenSource.CreateLinkedTokenSource(cancellation);
        budget.CancelAfter(TimeSpan.FromMilliseconds(1500));
        for (var attempt = 0; attempt < 2 && !budget.IsCancellationRequested; attempt++)
        {
            var slice = attempt == 0 ? 650 : 850;
            using var read = CancellationTokenSource.CreateLinkedTokenSource(budget.Token);
            read.CancelAfter(slice);
            var playlist = await Forward(port, password, new Checked("playlist.json", ""), read.Token);
            if (playlist == AuthRefusal) return playlist; // preserve the existing VLC password repair signal
            if (playlist.status != 200) continue;
            using var doc = JsonDocument.Parse(playlist.body);
            var status = await Forward(port, password, new Checked("status.json", ""), read.Token);
            if (status == AuthRefusal) return status;
            if (status.status != 200) continue;
            try
            {
                using var body = JsonDocument.Parse(status.body);
                if (!body.RootElement.TryGetProperty("state", out var state)) continue;
                if (state.GetString() == "stopped") return (409, "{\"error\":\"no verified playback item\"}");
                if (state.GetString() is not ("playing" or "paused")) continue;
                if (!doc.RootElement.TryGetProperty("uri", out var u) || u.GetString() is not string uri ||
                    !doc.RootElement.TryGetProperty("itemId", out var id) || !id.TryGetInt64(out var itemId) ||
                    !body.RootElement.TryGetProperty("currentplid", out var sid) || !sid.TryGetInt64(out var statusId) || itemId != statusId) continue;
                if (expectedTapStamp != null && TapStamp(observedIncarnation, uri, itemId) != expectedTapStamp)
                    return (409, "{\"error\":\"playback item changed\"}");
                var observed = MediaRelay.ObserveOwnership(uri, port, token, markerProbe);
                if (observed.Own == false) return (409, "{\"error\":\"foreign playback item\"}");
                if (observed.ProbeUnavailable || (observed.Own == null && RelayShape.IsMatch(uri))) return OwnershipUnavailable;
                confirmedState?.Invoke(state.GetString()!);
                return null; // exact owner or a PC-local (redacted) input
            }
            catch (JsonException) { }
            catch (InvalidOperationException) { }
        }
        return OwnershipUnavailable;
    }

    internal static async Task<bool> IsCurrentItem(int port, string password, string uri, CancellationToken cancellation = default)
    {
        var answer = await Forward(port, password, new Checked("playlist.json", ""), cancellation);
        if (answer.status != 200) return false;
        using var doc = JsonDocument.Parse(answer.body);
        return doc.RootElement.TryGetProperty("uri", out var u) && u.GetString() == uri;
    }

    private static (string Uri, long? Id)? FindCurrent(JsonElement el)
    {
        switch (el.ValueKind)
        {
            case JsonValueKind.Object:
            {
                string? uri = null;
                var current = false;
                long? id = null;
                JsonElement children = default;
                var hasChildren = false;
                foreach (var p in el.EnumerateObject())
                {
                    if (p.NameEquals("current") && p.Value.ValueKind == JsonValueKind.String && p.Value.GetString() == "current") current = true;
                    else if (p.NameEquals("uri") && p.Value.ValueKind == JsonValueKind.String) uri = p.Value.GetString();
                    else if (p.NameEquals("id") && p.Value.ValueKind == JsonValueKind.String && long.TryParse(p.Value.GetString(), out var n)) id = n;
                    else if (p.NameEquals("children") && p.Value.ValueKind == JsonValueKind.Array) { children = p.Value; hasChildren = true; }
                }
                if (current && !string.IsNullOrEmpty(uri)) return (uri, id);
                // Playlist order first: the sibling order VLC reports.
                if (hasChildren)
                {
                    var r = FindCurrent(children);
                    if (r != null) return r;
                }
                foreach (var p in el.EnumerateObject())
                {
                    if (p.NameEquals("children")) continue;
                    var r = FindCurrent(p.Value);
                    if (r != null) return r;
                }
                return null;
            }
            case JsonValueKind.Array:
                foreach (var item in el.EnumerateArray())
                {
                    var r = FindCurrent(item);
                    if (r != null) return r;
                }
                return null;
            default:
                return null;
        }
    }
}

/// <summary>
/// The movie from the phone, over the pinned TLS key of the phone's stream server, handed to VLC as a
/// loopback URL. VLC never sees the network address. Loopback only; the path holds an unguessable id.
/// </summary>
internal static class MediaRelay
{
    private sealed record Route(string Host, int Port, string PathAndQuery, byte[] Pin,
        int VlcPort, string? Owner, string? Title, EventWaitHandle? Presence);
    private static readonly ConcurrentDictionary<string, Route> Routes = new();
    private static readonly ConcurrentQueue<string> Order = new();
    // Positive proof for a recent exact item survives the foreign helper quitting while VLC
    // still reports its URI. Never turn lack of a marker into proof of PC-local playback.
    private static readonly object ObservedGate = new();
    private static readonly HashSet<(int port, string uri)> ObservedItems = new();
    private static readonly Queue<(int port, string uri)> ObservedOrder = new();
    private static readonly ConcurrentDictionary<string, HttpClient> Clients = new();
    private static readonly object Gate = new();
    private static TcpListener? _listener;
    private static int _port;
    // One play registers 1 movie + up to 8 subtitle routes; 64 keeps roughly seven
    // back-to-back plays of routes live, so a quick second play can no longer evict the
    // first play's active subtitle URLs (an evicted route 404s that subtitle fetch).
    private const int MaxRoutes = 64;
    private static readonly Regex StreamPath = new(@"^/s/[A-Za-z0-9_-]{1,128}/[0-9]{1,9}(/sub/[0-9]{1,6})?$", RegexOptions.CultureInvariant);
    private static readonly Regex LocalPath = new(@"^/m/[0-9a-f]{32}$", RegexOptions.CultureInvariant);

    /// <summary>The phone's stream URL must be https, on the address the phone is connecting from, a
    /// private address, a high port, and exactly the stream path shape. Returns the parsed URI or null.</summary>
    internal static Uri? CheckPhoneUrl(string url, IPAddress peer)
    {
        if (peer.IsIPv4MappedToIPv6) peer = peer.MapToIPv4();
        if (url.Length > 8192 || url.Any(char.IsControl)) return null;
        if (!Uri.TryCreate(url, UriKind.Absolute, out var u)) return null;
        if (u.Scheme != "https" || u.UserInfo.Length != 0 || u.Query.Length != 0 || u.Fragment.Length != 0) return null;
        if (!IPAddress.TryParse(u.Host, out var host) || host.AddressFamily != AddressFamily.InterNetwork) return null;
        if (!HttpServer.IsPrivateAddress(host) || IPAddress.IsLoopback(host) || !host.Equals(peer) || u.Port < 1024) return null;
        return StreamPath.IsMatch(u.AbsolutePath) ? u : null;
    }

    internal static byte[]? ParsePin(string? hex)
    {
        if (hex == null || hex.Length != 64) return null;
        try { return Convert.FromHexString(hex); } catch { return null; }
    }

    /// <summary>Register a phone URL and return the loopback URL VLC should open.</summary>
    internal static string Register(Uri phoneUrl, byte[] pin, int vlcPort = 0, string? owner = null, string? title = null)
    {
        EnsureListening();
        var id = Convert.ToHexString(RandomNumberGenerator.GetBytes(16)).ToLowerInvariant();
        var uri = $"http://127.0.0.1:{_port}/m/{id}";
        // The other helper can prove this exact relay is live without sharing a credential,
        // title or path. Windows releases the marker automatically when the helper exits.
        EventWaitHandle? presence = null;
        if (owner != null && OperatingSystem.IsWindows())
            presence = new EventWaitHandle(false, EventResetMode.ManualReset, PresenceName(uri, vlcPort));
        Routes[id] = new Route(phoneUrl.Host, phoneUrl.Port, phoneUrl.AbsolutePath, pin, vlcPort, owner, title, presence);
        if (owner != null) RememberItem(vlcPort, uri);
        Order.Enqueue(id);
        while (Order.Count > MaxRoutes && Order.TryDequeue(out var old))
            if (Routes.TryRemove(old, out var retired)) retired.Presence?.Dispose();
        return uri;
    }

    private static void RememberItem(int port, string uri)
    {
        lock (ObservedGate)
        {
            if (ObservedItems.Add((port, uri))) ObservedOrder.Enqueue((port, uri));
            while (ObservedOrder.Count > MaxRoutes) ObservedItems.Remove(ObservedOrder.Dequeue());
        }
    }

    private static string PresenceName(string uri, int vlcPort) => @"Local\PhoneVlcItemV1-" + vlcPort + "-" +
        Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(uri)));

    internal static (bool? Own, string? Title) Ownership(string uri, int vlcPort, string token)
    {
        var evidence = ObserveOwnership(uri, vlcPort, token);
        return (evidence.Own, evidence.Title);
    }

    internal static (bool? Own, string? Title, bool ProbeUnavailable) ObserveOwnership(string uri, int vlcPort, string token,
        Func<string, bool>? markerProbe = null)
    {
        if (!Uri.TryCreate(uri, UriKind.Absolute, out var item) || item.Scheme != "http" ||
            item.Host != "127.0.0.1" || !LocalPath.IsMatch(item.AbsolutePath) || item.AbsoluteUri != uri ||
            item.Query.Length != 0 || item.Fragment.Length != 0 || item.UserInfo.Length != 0) return (null, null, false);
        if (item.Port == _port && Routes.TryGetValue(item.AbsolutePath[3..], out var route) &&
            route.VlcPort == vlcPort && route.Owner is string owner)
        {
            var match = CryptographicOperations.FixedTimeEquals(Encoding.UTF8.GetBytes(owner), Encoding.UTF8.GetBytes(token));
            return match ? (true, route.Title, false) : (false, null, false);
        }
        var probeUnavailable = false;
        if (markerProbe != null || OperatingSystem.IsWindows())
        {
            try
            {
                if ((markerProbe ?? TryObserveMarker)(PresenceName(uri, vlcPort)))
                {
                    RememberItem(vlcPort, uri);
                    return (false, null, false);
                }
            }
            catch (UnauthorizedAccessException) { probeUnavailable = true; }
            catch (SecurityException) { probeUnavailable = true; }
            catch (IOException) { probeUnavailable = true; }
        }
        lock (ObservedGate)
            if (ObservedItems.Contains((vlcPort, uri))) return (false, null, false);
        return (null, null, probeUnavailable);
    }

    [System.Runtime.Versioning.SupportedOSPlatform("windows")]
    private static bool TryObserveMarker(string name)
    {
        if (!EventWaitHandleAcl.TryOpenExisting(name, EventWaitHandleRights.Synchronize, out var presence)) return false;
        presence.Dispose();
        return true;
    }

    private static void EnsureListening()
    {
        lock (Gate)
        {
            if (_listener != null) return;
            var l = new TcpListener(IPAddress.Loopback, 0);
            l.Start(16);
            _port = ((IPEndPoint)l.LocalEndpoint).Port;
            _listener = l;
            _ = Task.Run(() => AcceptLoop(l));
        }
    }

    private static async Task AcceptLoop(TcpListener l)
    {
        while (true)
        {
            TcpClient c;
            try { c = await l.AcceptTcpClientAsync(); }
            catch { return; }
            _ = Task.Run(() => Serve(c));
        }
    }

    private static bool PinMatches(X509Certificate? cert, byte[] pin)
    {
        if (cert == null) return false;
        try
        {
            if (cert is not X509Certificate2 x) return false;
            var spki = x.PublicKey.ExportSubjectPublicKeyInfo();
            return CryptographicOperations.FixedTimeEquals(SHA256.HashData(spki), pin);
        }
        catch { return false; }
    }

    private static HttpClient ClientFor(Route r)
    {
        var key = r.Host + ":" + r.Port + ":" + Convert.ToHexString(r.Pin);
        // Bounded: a phone that keeps changing port or pin cannot grow this without limit.
        if (Clients.Count >= 32 && !Clients.ContainsKey(key))
            foreach (var k in Clients.Keys.ToArray()) Clients.TryRemove(k, out _);   // not disposed: a stream still reading from one finishes; idle sockets time out
        return Clients.GetOrAdd(key, _ =>
        {
            var pin = r.Pin;
            var h = new SocketsHttpHandler
            {
                AllowAutoRedirect = false,
                UseProxy = false,
                UseCookies = false,
                PooledConnectionIdleTimeout = TimeSpan.FromSeconds(30),
                SslOptions = new SslClientAuthenticationOptions
                {
                    // The key is the identity (same recipe as the phone pinning the PC): chain and host name
                    // are not the decision. A different key means no bytes are requested at all.
                    RemoteCertificateValidationCallback = (_, cert, _, _) => PinMatches(cert, pin),
                    TargetHost = "bingemote-phone",
                },
            };
            return new HttpClient(h) { Timeout = Timeout.InfiniteTimeSpan };
        });
    }

    private static async Task Serve(TcpClient tc)
    {
        using var _tc = tc;
        try
        {
            tc.NoDelay = true;
            var stream = tc.GetStream();
            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(10));
            var head = await ReadHead(stream, cts.Token);
            if (head == null) return;
            var lines = head.Split("\r\n");
            var first = lines[0].Split(' ');
            if (first.Length < 2 || (first[0] != "GET" && first[0] != "HEAD")) { await Simple(stream, 405, "Method Not Allowed"); return; }
            var path = first[1];
            if (!LocalPath.IsMatch(path) || !Routes.TryGetValue(path[3..], out var route)) { await Simple(stream, 404, "Not Found"); return; }
            string? range = null;
            foreach (var line in lines.Skip(1))
                if (line.StartsWith("Range:", StringComparison.OrdinalIgnoreCase)) range = line[6..].Trim();
            if (range != null && (range.Length > 100 || range.Any(char.IsControl))) { await Simple(stream, 400, "Bad Request"); return; }

            var client = ClientFor(route);
            using var req = new HttpRequestMessage(first[0] == "HEAD" ? HttpMethod.Head : HttpMethod.Get, $"https://{route.Host}:{route.Port}{route.PathAndQuery}");
            if (range != null) req.Headers.TryAddWithoutValidation("Range", range);
            using var connectCts = new CancellationTokenSource(TimeSpan.FromSeconds(10));
            using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, connectCts.Token);
            var sb = new StringBuilder();
            sb.Append($"HTTP/1.1 {(int)resp.StatusCode} {resp.ReasonPhrase ?? "OK"}\r\n");
            if (resp.Content.Headers.ContentType != null) sb.Append($"Content-Type: {resp.Content.Headers.ContentType}\r\n");
            if (resp.Content.Headers.ContentLength is long len) sb.Append($"Content-Length: {len}\r\n");
            if (resp.Content.Headers.ContentRange != null) sb.Append($"Content-Range: {resp.Content.Headers.ContentRange}\r\n");
            sb.Append("Accept-Ranges: bytes\r\nConnection: close\r\n\r\n");
            await stream.WriteAsync(Encoding.ASCII.GetBytes(sb.ToString()));
            if (first[0] == "HEAD") return;
            await using var body = await resp.Content.ReadAsStreamAsync();
            var buf = new byte[64 * 1024];
            while (true)
            {
                // The phone must keep delivering: no bytes for 30 s ends this response (VLC then retries or fails cleanly).
                using var idle = new CancellationTokenSource(TimeSpan.FromSeconds(30));
                var n = await body.ReadAsync(buf, idle.Token);
                if (n == 0) break;
                await stream.WriteAsync(buf.AsMemory(0, n));
            }
        }
        catch { /* VLC closed (a seek) or the phone went away: nothing to report */ }
    }

    private static async Task<string?> ReadHead(NetworkStream s, CancellationToken ct)
    {
        var buf = new byte[16 * 1024];
        var n = 0;
        while (n < buf.Length)
        {
            var r = await s.ReadAsync(buf.AsMemory(n), ct);
            if (r == 0) return null;
            n += r;
            var text = Encoding.ASCII.GetString(buf, 0, n);
            var end = text.IndexOf("\r\n\r\n", StringComparison.Ordinal);
            if (end >= 0) return text[..end];
        }
        return null;
    }

    private static async Task Simple(NetworkStream s, int code, string text) =>
        await s.WriteAsync(Encoding.ASCII.GetBytes($"HTTP/1.1 {code} {text}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"));
}
