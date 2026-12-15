using System.Net.Sockets;
using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Net;
using System.Text;
using System.Text.Json;

namespace BingeMoteHelper;

internal sealed partial class HttpServer : IDisposable
{
    // Bumped on every play-stream and every subtitle selection. The automatic "subtitles off"
    // below only fires for the play-stream that started it and never after a later selection.
    private static int _playGen;
    // Serializes "bump the generation + change subtitles" against the automatic "recheck + subtitles off",
    // so the automatic command can never land after a pick that bumped the counter.
    private static readonly SemaphoreSlim _subGate = new(1, 1);

    // A play bumps the generation under the same gate, held only for the increment, so the automatic
    // command's check-then-send cannot interleave with a new play.
    private static async Task<int> BumpPlayGen()
    {
        await _subGate.WaitAsync();
        try { return Interlocked.Increment(ref _playGen); }
        finally { _subGate.Release(); }
    }

    private static async Task SubtitlesOffOnceStarted(int vport, string vpw, int gen, string item)
    {
        try
        {
            for (var i = 0; i < 120; i++)
            {
                await Task.Delay(250);
                if (Volatile.Read(ref _playGen) != gen) return;
                var st = await VlcRelay.Forward(vport, vpw, new VlcRelay.Checked("status.json", ""));
                if (st.status != 200) continue;
                var flat = st.body.Replace(" ", "");
                if (flat.Contains("\"state\":\"playing\"") && flat.Contains("\"Type\":\"Subtitle\""))
                {
                    await _subGate.WaitAsync();
                    try
                    {
                        if (Volatile.Read(ref _playGen) != gen) return;
                        var answer = await CoordinatedVlc.Run(vport, vpw, async (scope, ct) =>
                        {
                            var incarnation = CoordinatedVlc.Incarnation(vport);
                            if (incarnation == null) return CoordinatedVlc.NotSent(503, "{}");
                            var current = await CoordinatedVlc.ReadItem(vport, vpw, ct);
                            if (current is not { Playing: true } || current.Key != item)
                                return CoordinatedVlc.NotSent(409, "{}");
                            return await VlcRelay.DispatchPlayback(scope, vport, vpw,
                                new("status.json", "command=subtitle_track&val=-1"), observedIncarnation: incarnation);
                        });
                        if (answer.Status == 409) continue;
                    }
                    finally { _subGate.Release(); }
                    return;
                }
            }
        }
        catch { /* best effort: subtitles stay as VLC chose */ }
    }

    private void Loop()
    {
        while (_running)
        {
            HttpListenerContext ctx;
            try { ctx = _listener.GetContext(); }
            catch { break; }
            Task.Run(async () => await Handle(ctx));
        }
    }

    // The Host header may be a bracketed IPv6 literal ([fd00::1]:8492); a naive
    // Split(':') would cut it at the first colon inside the brackets. Strip the
    // brackets and any :port so IPAddress.TryParse sees the bare address.
    internal static string HostNameFromHeader(string? hostHeader)
    {
        var h = (hostHeader ?? "").Trim();
        if (h.StartsWith("[", StringComparison.Ordinal))
        {
            var close = h.IndexOf(']');
            return close > 1 ? h.Substring(1, close - 1) : h;
        }
        var colon = h.IndexOf(':');
        return colon >= 0 ? h.Substring(0, colon) : h;
    }

    private static (int port, string password) VlcLoopbackTarget() =>
        (int.TryParse(VlcSetup.ReadVlcrcValue("http-port"), out var p) && p is > 0 and <= 65535 ? p : 8080, VlcSetup.EffectivePassword() ?? "");

    private static string ReadBody(HttpListenerRequest req)
    {
        if (req.ContentLength64 > 64 * 1024) throw new InvalidDataException("Request too large");
        return ReadBoundedBody(req.InputStream).GetAwaiter().GetResult();
    }

    internal static async Task<string> ReadBoundedBody(Stream input) {
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        using var output = new MemoryStream();
        var buffer = new byte[4096];
        while (true) {
            var n = await input.ReadAsync(buffer.AsMemory(), timeout.Token).AsTask().WaitAsync(timeout.Token);
            if (n == 0) break;
            if (output.Length + n > 64 * 1024) throw new InvalidDataException("Request too large");
            output.Write(buffer, 0, n);
        }
        return Encoding.UTF8.GetString(output.ToArray());
    }

    private static void Reply(HttpListenerResponse res, int code, string json)
    {
        var bytes = Encoding.UTF8.GetBytes(json);
        res.StatusCode = code;
        res.ContentType = "application/json";
        res.ContentLength64 = bytes.Length;
        res.OutputStream.Write(bytes, 0, bytes.Length);
        res.OutputStream.Close();
    }

    /// <summary>Loopback or RFC1918 / link-local: a home network, not the internet.</summary>
    internal static bool IsPrivateAddress(IPAddress ip)
    {
        if (IPAddress.IsLoopback(ip)) return true;
        var b = ip.GetAddressBytes();
        if (b.Length != 4) return false;
        return b[0] == 10
               || (b[0] == 172 && b[1] >= 16 && b[1] <= 31)
               || (b[0] == 192 && b[1] == 168)
               || (b[0] == 169 && b[1] == 254);
    }

    private static bool ConstantTimeEq(string a, string b)
    {
        var ab = Encoding.UTF8.GetBytes(a);
        var bb = Encoding.UTF8.GetBytes(b);
        return CryptographicOperations.FixedTimeEquals(
            ab.Length == bb.Length ? ab : new byte[bb.Length], bb) && a.Length == b.Length;
    }

    public void Dispose()
    {
        _running = false;
        try { _listener.Stop(); } catch { }
    }
    internal static string MapProbeAuth(int code) => VlcSetupStatus.MapProbeAuth(code);


}
