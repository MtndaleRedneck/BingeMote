using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using BingeMoteHelper;
using Xunit;

namespace BingeMoteHelper.Tests;

public class VlcRelayTests
{
    [Fact]
    public void OwnershipAndTitleRequireTheExactRouteTargetAndStarter()
    {
        var source = new Uri("https://192.168.77.2:54321/s/fictional/5");
        var first = MediaRelay.Register(source, new byte[32], 8080, "first-pair", "First item");
        var second = MediaRelay.Register(source, new byte[32], 8080, "second-pair", "Second item");
        Assert.NotEqual(first, second);
        Assert.Equal(((bool?)true, "First item"), MediaRelay.Ownership(first, 8080, "first-pair"));
        Assert.Equal(((bool?)false, (string?)null), MediaRelay.Ownership(first, 8080, "second-pair"));
        Assert.Equal(((bool?)true, "Second item"), MediaRelay.Ownership(second, 8080, "second-pair"));
        Assert.Equal(((bool?)false, (string?)null), MediaRelay.Ownership(second, 8080, "first-pair"));
        Assert.Null(MediaRelay.Ownership(first, 8081, "first-pair").Own);
        var legacy = MediaRelay.Register(source, new byte[32]);
        Assert.Null(MediaRelay.Ownership(legacy, 8080, "first-pair").Own);
        Assert.Null(MediaRelay.Ownership("http://127.0.0.1:1/m/00000000000000000000000000000000", 8080, "first-pair").Own);
        var filtered = (200, System.Text.Json.JsonSerializer.Serialize(new { uri = first }));
        Assert.Contains("First item", VlcRelay.AnnotatePlaylist(filtered, 8080, "first-pair").body);
        Assert.DoesNotContain("First item", VlcRelay.AnnotatePlaylist(filtered, 8080, "second-pair").body);
    }

    [Theory]
    [InlineData("status.json", "", "")]
    [InlineData("status.json", "command=pl_pause", "command=pl_pause")]
    [InlineData("status.json", "command=fullscreen", "command=fullscreen")]
    [InlineData("status.json", "command=seek&val=%2B10s", "command=seek&val=%2B10s")]
    [InlineData("status.json", "command=seek&val=120", "command=seek&val=120")]
    [InlineData("status.json", "command=volume&val=256", "command=volume&val=256")]
    [InlineData("status.json", "command=subtitle_track&val=-1", "command=subtitle_track&val=-1")]
    public void AppRequestsPass(string page, string query, string expected)
    {
        var c = VlcRelay.Validate(page, query, out _);
        Assert.NotNull(c);
        Assert.Equal(expected, c!.Query);
    }

    [Fact]
    public void LocalFilePlayPassesAndIsRebuilt()
    {
        var uri = "file:///C:/Movies/My%20Film.mkv";
        var c = VlcRelay.Validate("status.json", "command=in_play&input=" + Uri.EscapeDataString(uri), out _);
        Assert.NotNull(c);
        Assert.Equal("command=in_play&input=" + Uri.EscapeDataString(uri), c!.Query);
    }

    [Theory]
    [InlineData("status.json", "command=pl_empty")]
    [InlineData("status.json", "command=in_play&input=http%3A%2F%2Fexample.com%2Fa.mkv")]
    [InlineData("status.json", "command=in_play&input=file%3A%2F%2F%2FC%3A%2Fa.exe")]
    [InlineData("status.json", "command=in_play&input=file%3A%2F%2F%2FC%3A%2Fa.mkv&option=%3Asout%3Dx")]
    [InlineData("status.json", "command=pl_pause&extra=1")]
    [InlineData("status.json", "command=seek&val=abc")]
    [InlineData("status.json", "command=seek")]
    [InlineData("status.json", "command=pl_pause&command=pl_pause")]
    [InlineData("../status.json", "")]
    [InlineData("browse.json", "dir=C%3A%5C&uri=file%3A%2F%2F%2FC%3A")]
    [InlineData("browse.json", "")]
    [InlineData(null, "")]
    public void EverythingElseIsRefused(string? page, string query)
    {
        Assert.Null(VlcRelay.Validate(page, query, out var why));
        Assert.False(string.IsNullOrEmpty(why));
    }

    [Fact]
    public void BrowsePassesWithOneKey()
    {
        Assert.NotNull(VlcRelay.Validate("browse.json", "dir=C%3A%5CMovies", out _));
        Assert.NotNull(VlcRelay.Validate("browse.json", "uri=file%3A%2F%2F%2FC%3A%2FMovies", out _));
        Assert.Null(VlcRelay.Validate("browse.json", "uri=smb%3A%2F%2Fhost%2Fshare", out _));
        Assert.Null(VlcRelay.Validate("browse.json", "dir=%5C%5Cattacker%5Cshare", out _));
        Assert.Null(VlcRelay.Validate("browse.json", "dir=%2F%2Fattacker%2Fshare", out _));
        Assert.Null(VlcRelay.Validate("browse.json", "uri=file%3A%2F%2F%2F%5C%5Cattacker%5Cshare", out _));
        Assert.False(VlcRelay.IsLocalVideoUri("file:///\\\\attacker\\share\\a.mkv"));
        Assert.Null(VlcRelay.Validate("browse.json", "uri=http%3A%2F%2F127.0.0.1%3A9%2F", out _));
        Assert.Null(VlcRelay.Validate("browse.json", "dir=http%3A%2F%2F127.0.0.1%3A9%2F", out _));
    }

    [Theory]
    [InlineData("https://192.168.1.50:40000/s/abc123/1", true)]
    [InlineData("https://192.168.1.50:40000/s/abc123/1/sub/2", true)]
    [InlineData("http://192.168.1.50:40000/s/abc123/1", false)]      // plain http is no longer accepted
    [InlineData("https://192.168.1.51:40000/s/abc123/1", false)]     // not the phone's own address
    [InlineData("https://192.168.1.50:80/s/abc123/1", false)]        // low port
    [InlineData("https://192.168.1.50:40000/s/abc123/1?x=1", false)]
    [InlineData("https://192.168.1.50:40000/other", false)]
    [InlineData("https://user@192.168.1.50:40000/s/abc123/1", false)]
    public void PhoneUrlShape(string url, bool ok)
    {
        var u = MediaRelay.CheckPhoneUrl(url, IPAddress.Parse("192.168.1.50"));
        Assert.Equal(ok, u != null);
    }

    [Fact]
    public void PublicAddressIsRefused()
    {
        Assert.Null(MediaRelay.CheckPhoneUrl("https://8.8.8.8:40000/s/abc/1", IPAddress.Parse("8.8.8.8")));
    }

    [Fact]
    public void PinParsing()
    {
        Assert.Null(MediaRelay.ParsePin(null));
        Assert.Null(MediaRelay.ParsePin("abcd"));
        Assert.Null(MediaRelay.ParsePin(new string('z', 64)));
        Assert.NotNull(MediaRelay.ParsePin(new string('a', 64)));
    }

    // A fake phone: TLS server with a self-signed key serving 256 bytes with Range support.
    private static (TcpListener l, byte[] pin, X509Certificate2 cert) StartFakePhone(byte[] data)
    {
        using var ec = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        var req = new CertificateRequest("CN=phone", ec, HashAlgorithmName.SHA256);
        var cert0 = req.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddDays(1));
        var cert = new X509Certificate2(cert0.Export(X509ContentType.Pfx));
        var pin = SHA256.HashData(cert.PublicKey.ExportSubjectPublicKeyInfo());
        var l = new TcpListener(IPAddress.Loopback, 0); l.Start();
        _ = Task.Run(async () =>
        {
            while (true)
            {
                TcpClient c;
                try { c = await l.AcceptTcpClientAsync(); } catch { return; }
                _ = Task.Run(async () =>
                {
                    try
                    {
                        using var _c = c;
                        using var ssl = new SslStream(c.GetStream());
                        await ssl.AuthenticateAsServerAsync(cert);
                        var buf = new byte[4096]; var n = await ssl.ReadAsync(buf);
                        var head = Encoding.ASCII.GetString(buf, 0, n);
                        var from = 0; var to = data.Length - 1; var status = "200 OK"; string extra = "";
                        var m = System.Text.RegularExpressions.Regex.Match(head, @"Range: bytes=(\d+)-(\d*)", System.Text.RegularExpressions.RegexOptions.IgnoreCase);
                        if (m.Success)
                        {
                            from = int.Parse(m.Groups[1].Value);
                            if (m.Groups[2].Value.Length > 0) to = int.Parse(m.Groups[2].Value);
                            status = "206 Partial Content"; extra = $"Content-Range: bytes {from}-{to}/{data.Length}\r\n";
                        }
                        var body = data[from..(to + 1)];
                        await ssl.WriteAsync(Encoding.ASCII.GetBytes($"HTTP/1.1 {status}\r\nContent-Type: video/mp4\r\nContent-Length: {body.Length}\r\n{extra}Connection: close\r\n\r\n"));
                        await ssl.WriteAsync(body);
                        await ssl.FlushAsync();
                    }
                    catch { }
                });
            }
        });
        return (l, pin, cert);
    }

    private static async Task<(string head, byte[] body)> LocalGet(string url, string? range)
    {
        var u = new Uri(url);
        using var tc = new TcpClient(); await tc.ConnectAsync(IPAddress.Loopback, u.Port);
        var s = tc.GetStream();
        await s.WriteAsync(Encoding.ASCII.GetBytes($"GET {u.AbsolutePath} HTTP/1.1\r\nHost: x\r\n" + (range != null ? $"Range: {range}\r\n" : "") + "\r\n"));
        using var ms = new MemoryStream(); await s.CopyToAsync(ms);
        var all = ms.ToArray(); var text = Encoding.ASCII.GetString(all);
        var end = text.IndexOf("\r\n\r\n", StringComparison.Ordinal);
        return (end < 0 ? text : text[..end], end < 0 ? Array.Empty<byte>() : all[(end + 4)..]);
    }

    [Fact]
    public async Task RelayServesThroughThePinnedKeyAndSeeks()
    {
        var data = Enumerable.Range(0, 256).Select(i => (byte)i).ToArray();
        var (l, pin, cert) = StartFakePhone(data);
        try
        {
            var port = ((IPEndPoint)l.LocalEndpoint).Port;
            var local = MediaRelay.Register(new Uri($"https://127.0.0.1:{port}/s/tok/1"), pin);
            Assert.StartsWith("http://127.0.0.1:", local);
            var full = await LocalGet(local, null);
            Assert.StartsWith("HTTP/1.1 200", full.head);
            Assert.Equal(data, full.body);
            var part = await LocalGet(local, "bytes=100-109");
            Assert.StartsWith("HTTP/1.1 206", part.head);
            Assert.Contains("Content-Range: bytes 100-109/256", part.head);
            Assert.Equal(data[100..110], part.body);
        }
        finally { l.Stop(); cert.Dispose(); }
    }

    [Fact]
    public async Task WrongKeyGetsNoBytes()
    {
        var data = Enumerable.Range(0, 256).Select(i => (byte)i).ToArray();
        var (l, _, cert) = StartFakePhone(data);
        try
        {
            var port = ((IPEndPoint)l.LocalEndpoint).Port;
            var wrongPin = SHA256.HashData(Encoding.ASCII.GetBytes("someone else"));
            var local = MediaRelay.Register(new Uri($"https://127.0.0.1:{port}/s/tok/1"), wrongPin);
            var r = await LocalGet(local, null);
            Assert.Empty(r.body);
            Assert.DoesNotContain("200", r.head.Split("\r\n")[0]);
        }
        finally { l.Stop(); cert.Dispose(); }
    }

    [Fact]
    public async Task UnknownLocalPathIs404()
    {
        var local = MediaRelay.Register(new Uri("https://127.0.0.1:65000/s/tok/1"), new byte[32]);
        var bad = new Uri(new Uri(local), "/m/" + new string('0', 32)).ToString();
        var r = await LocalGet(bad, null);
        Assert.StartsWith("HTTP/1.1 404", r.head);
    }

    [Fact]
    public void PlaylistPassesWithoutParametersOnly()
    {
        var c = VlcRelay.Validate("playlist.json", "", out _);
        Assert.NotNull(c);
        Assert.Equal("playlist.json", c!.Page);
        Assert.Equal("", c.Query);
        Assert.Null(VlcRelay.Validate("playlist.json", "x=1", out var why));
        Assert.False(string.IsNullOrEmpty(why));
    }

    // Real VLC 3.0.16 lua http capture shape (2026-12-03): the playing item sits in the
    // "Playlist" node's children, flagged current, next to a "Media Library" subtree.
    private const string RealPlaylist = "{\"type\":\"node\",\"ro\":\"rw\",\"id\":\"0\",\"name\":\"\",\"children\":["
        + "{\"type\":\"node\",\"ro\":\"ro\",\"id\":\"1\",\"name\":\"Playlist\",\"children\":["
        + "{\"current\":\"current\",\"ro\":\"rw\",\"id\":\"3\",\"name\":\"e53571cf7f9010937ac2dfdaf2c006a7-notag\",\"uri\":\"http://127.0.0.1:8901/m/e53571cf7f9010937ac2dfdaf2c006a7\",\"duration\":30,\"type\":\"leaf\"}]},"
        + "{\"type\":\"node\",\"ro\":\"ro\",\"id\":\"2\",\"name\":\"Media Library\",\"children\":[{\"id\":\"4\",\"name\":\"Private Home Videos\",\"uri\":\"file:///D:/library/Private%20Home%20Videos.mkv\",\"type\":\"leaf\"}]}]}";

    private const string FilterKey = "vlc-test-password";

    [Fact]
    public void PlaylistFilterKeepsOnlyThePlayingItemsUri()
    {
        var filtered = VlcRelay.FilterCurrentUri(RealPlaylist, FilterKey);
        Assert.Equal("{\"uri\":\"http://127.0.0.1:8901/m/e53571cf7f9010937ac2dfdaf2c006a7\"}", filtered);
        // The rest of the library never crosses to the phone: no names, no other uris.
        Assert.DoesNotContain("Media Library", filtered);
        Assert.DoesNotContain("Private Home Videos", filtered);
        Assert.DoesNotContain("D:/library", filtered);
    }

    [Fact]
    public void PlaylistFilterAnswersEmptyWhenNothingIsCurrent()
    {
        Assert.Equal("{}", VlcRelay.FilterCurrentUri(RealPlaylist.Replace("\"current\":\"current\",", ""), FilterKey));
    }

    [Fact]
    public void PlaylistFilterFirstCurrentInDocumentOrderWins()
    {
        var two = RealPlaylist.Replace("\"name\":\"Private Home Videos\"", "\"current\":\"current\",\"name\":\"Private Home Videos\"");
        Assert.Equal("{\"uri\":\"http://127.0.0.1:8901/m/e53571cf7f9010937ac2dfdaf2c006a7\"}", VlcRelay.FilterCurrentUri(two, FilterKey));
    }

    [Fact]
    public void PlaylistFilterRefusesGarbageAndUnboundedNesting()
    {
        Assert.Null(VlcRelay.FilterCurrentUri("not json", FilterKey));
        var deep = string.Concat(Enumerable.Repeat("{\"children\":", 500)) + "[]" + string.Concat(Enumerable.Repeat("}", 500));
        Assert.Null(VlcRelay.FilterCurrentUri(deep, FilterKey));
    }

    [Fact]
    public void PlaylistFilterHashesAnythingThatIsNotTheRelayShape()
    {
        // A local file path: the phone gets a stable opaque key, never the path.
        var file = RealPlaylist.Replace("http://127.0.0.1:8901/m/e53571cf7f9010937ac2dfdaf2c006a7", "file:///D:/movies/My%20Movie.mkv");
        var a = VlcRelay.FilterCurrentUri(file, FilterKey);
        var b = VlcRelay.FilterCurrentUri(file, FilterKey);
        Assert.Equal(a, b);   // stable across polls, so per-video phone state keys on it
        Assert.StartsWith("{\"uri\":\"hmac256:", a);
        Assert.DoesNotContain("D:/movies", a);
        Assert.DoesNotContain("My%20Movie", a);
        // A network stream URL carrying credentials: no scheme, user, token or host crosses.
        var stream = RealPlaylist.Replace("http://127.0.0.1:8901/m/e53571cf7f9010937ac2dfdaf2c006a7", "https://user:secret-token-9@example.com:8443/live/stream.m3u8?session=abc123");
        var s = VlcRelay.FilterCurrentUri(stream, FilterKey);
        Assert.StartsWith("{\"uri\":\"hmac256:", s);
        Assert.DoesNotContain("secret-token-9", s);
        Assert.DoesNotContain("example.com", s);
        Assert.DoesNotContain("abc123", s);
        Assert.NotEqual(a, s);   // distinct items keep distinct keys
        // A different HMAC key gives a different opaque id (key rollover re-keys, never leaks).
        Assert.NotEqual(a, VlcRelay.FilterCurrentUri(file, "other-password"));
        // The relay shape itself passes through untouched.
        Assert.Equal("{\"uri\":\"http://127.0.0.1:8901/m/e53571cf7f9010937ac2dfdaf2c006a7\"}",
            VlcRelay.FilterCurrentUri(RealPlaylist, FilterKey));
    }
}

public class ProbeAuthMappingTests
{
    [Theory]
    [InlineData(200, "ok")]
    [InlineData(401, "stale")]
    [InlineData(0, "closed")]
    [InlineData(403, "unprobed")]
    [InlineData(500, "unprobed")]
    [InlineData(302, "unprobed")]
    public void ProbeAuthMapsOnlyVerifiedAnswers(int code, string expected)
    {
        // A VLC that ANSWERS with anything but 200/401 is not "closed": the phone must not
        // read an unexplained answer as the green "VLC is simply closed" (ChatGPT's 223b703
        // release blocker / I2's D2).
        Assert.Equal(expected, HttpServer.MapProbeAuth(code));
    }
}
