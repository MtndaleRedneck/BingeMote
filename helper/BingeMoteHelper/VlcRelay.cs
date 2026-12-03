using System.Collections.Concurrent;
using System.Net;
using System.Net.Http;
using System.Net.Security;
using System.Net.Sockets;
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
    internal static async Task<(int status, string body)> Forward(int port, string password, Checked c)
    {
        try
        {
            var url = $"http://127.0.0.1:{port}/requests/{c.Page}" + (c.Query.Length > 0 ? "?" + c.Query : "");
            using var req = new HttpRequestMessage(HttpMethod.Get, url);
            req.Headers.Authorization = new("Basic", Convert.ToBase64String(Encoding.UTF8.GetBytes(":" + password)));
            using var resp = await Vlc.SendAsync(req, HttpCompletionOption.ResponseHeadersRead);
            if (resp.StatusCode == HttpStatusCode.Unauthorized) return (422, "{\"error\":\"vlc rejected the password\"}");
            if (!resp.IsSuccessStatusCode) return (502, "{\"error\":\"vlc error\",\"code\":" + (int)resp.StatusCode + "}");
            await using var stream = await resp.Content.ReadAsStreamAsync();
            using var buf = new MemoryStream();
            var chunk = new byte[8192];
            while (true)
            {
                var n = await stream.ReadAsync(chunk);
                if (n == 0) break;
                if (buf.Length + n > 2 * 1024 * 1024) return (502, "{\"error\":\"vlc answer too large\"}");
                buf.Write(chunk, 0, n);
            }
            var body = Encoding.UTF8.GetString(buf.ToArray());
            if (c.Page == "playlist.json")
            {
                var filtered = FilterCurrentUri(body, password);
                if (filtered == null) return (502, "{\"error\":\"bad playlist\"}");
                return (200, filtered);
            }
            return (200, body);
        }
        catch (TaskCanceledException) { return (504, "{\"error\":\"vlc timeout\"}"); }
        catch (Exception) { return (502, "{\"error\":\"vlc unreachable\"}"); }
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
    internal static string? FilterCurrentUri(string body, string key)
    {
        try
        {
            using var doc = JsonDocument.Parse(body, new JsonDocumentOptions { MaxDepth = 32 });
            var uri = FindCurrent(doc.RootElement);
            if (uri == null) return "{}";
            if (!RelayShape.IsMatch(uri))
            {
                using var h = new HMACSHA256(Encoding.UTF8.GetBytes(key));
                uri = "hmac256:" + Convert.ToHexString(h.ComputeHash(Encoding.UTF8.GetBytes(uri)))[..32].ToLowerInvariant();
            }
            return "{\"uri\":" + JsonSerializer.Serialize(uri) + "}";
        }
        catch { return null; }
    }

    private static string? FindCurrent(JsonElement el)
    {
        switch (el.ValueKind)
        {
            case JsonValueKind.Object:
            {
                string? uri = null;
                var current = false;
                JsonElement children = default;
                var hasChildren = false;
                foreach (var p in el.EnumerateObject())
                {
                    if (p.NameEquals("current") && p.Value.ValueKind == JsonValueKind.String && p.Value.GetString() == "current") current = true;
                    else if (p.NameEquals("uri") && p.Value.ValueKind == JsonValueKind.String) uri = p.Value.GetString();
                    else if (p.NameEquals("children") && p.Value.ValueKind == JsonValueKind.Array) { children = p.Value; hasChildren = true; }
                }
                if (current && !string.IsNullOrEmpty(uri)) return uri;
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
    private sealed record Route(string Host, int Port, string PathAndQuery, byte[] Pin);
    private static readonly ConcurrentDictionary<string, Route> Routes = new();
    private static readonly ConcurrentQueue<string> Order = new();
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
    internal static string Register(Uri phoneUrl, byte[] pin)
    {
        EnsureListening();
        var id = Convert.ToHexString(RandomNumberGenerator.GetBytes(16)).ToLowerInvariant();
        Routes[id] = new Route(phoneUrl.Host, phoneUrl.Port, phoneUrl.AbsolutePath, pin);
        Order.Enqueue(id);
        while (Order.Count > MaxRoutes && Order.TryDequeue(out var old)) Routes.TryRemove(old, out _);
        return $"http://127.0.0.1:{_port}/m/{id}";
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
