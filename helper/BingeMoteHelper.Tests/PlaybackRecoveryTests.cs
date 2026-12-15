using System.Text.Json;
using PlaybackCoordination;
using Xunit;

namespace BingeMoteHelper.Tests;

// Real recovery decisions (CoordinatedVlc.Reconcile) against a fake VLC on loopback, through the
// IncarnationProbe seam (production default null = real Windows listener table). No VLC process,
// no native claims: native route proof is CI e2e.
[Collection("ProgramState")]
public class PlaybackRecoveryTests : IDisposable
{
    private const int Port = 8099;
    private const string Pw = "fixture";
    private const string Relay = "http://127.0.0.1:8099/m/0123456789abcdef0123456789abcdef";
    private readonly System.Net.HttpListener listener = new();
    private string state = "stopped";
    private string? uri;
    private long id = 7;
    private bool auth = true;

    public PlaybackRecoveryTests()
    {
        listener.Prefixes.Add("http://127.0.0.1:" + Port + "/");
        listener.Start();
        CoordinatedVlc.IncarnationProbe = _ => "4242:777333";
        _ = Task.Run(async () =>
        {
            while (listener.IsListening)
            {
                System.Net.HttpListenerContext ctx;
                try { ctx = await listener.GetContextAsync(); } catch { break; }
                var header = ctx.Request.Headers["Authorization"];
                if (!auth || header != "Basic " + Convert.ToBase64String(System.Text.Encoding.UTF8.GetBytes(":" + Pw)))
                { ctx.Response.StatusCode = 401; ctx.Response.Close(); continue; }
                var path = ctx.Request.Url!.AbsolutePath;
                string body;
                if (path == "/requests/status.json")
                    body = state == "stopped" ? "{\"state\":\"stopped\"}" : "{\"state\":\"" + state + "\",\"currentplid\":" + id + "}";
                else if (path == "/requests/playlist.json")
                    body = uri == null ? "{\"children\":[]}" : "{\"children\":[{\"current\":\"current\",\"uri\":\"" + uri + "\",\"id\":\"" + id + "\"}]}";
                else body = "{}";
                var bytes = System.Text.Encoding.UTF8.GetBytes(body);
                ctx.Response.StatusCode = 200;
                try { await ctx.Response.OutputStream.WriteAsync(bytes); } catch { }
                ctx.Response.Close();
            }
        });
    }

    public void Dispose()
    {
        CoordinatedVlc.IncarnationProbe = null;
        listener.Stop();
    }

    private static Task<bool> Reconcile(PlaybackLane.Pending p)
    {
        var m = typeof(CoordinatedVlc).GetMethod("Reconcile", System.Reflection.BindingFlags.NonPublic | System.Reflection.BindingFlags.Static)!;
        return (Task<bool>)m.Invoke(null, new object[] { Port, Pw, p, CancellationToken.None })!;
    }

    [Fact]
    public async Task StreamRecordSettlesOnExactRelayEvidence()
    {
        state = "playing"; uri = Relay;
        Assert.True(await Reconcile(new PlaybackLane.Pending(1, Guid.NewGuid(), Relay, "4242:777333", 2)));
    }

    [Fact]
    public async Task LibraryStaleSameItemKeepsUncertainty()
    {
        var fileUri = new Uri(Path.GetFullPath("/tmp/library/movie.mkv")).AbsoluteUri;
        var key = VlcRelay.ItemKey(fileUri, Pw)!;
        state = "playing"; uri = fileUri;
        Assert.False(await Reconcile(new PlaybackLane.Pending(1, Guid.NewGuid(), key, "4242:777333", 2, key, 7)));
    }

    [Fact]
    public async Task LibraryFreshTransitionSettles()
    {
        var fileUri = new Uri(Path.GetFullPath("/tmp/library/movie.mkv")).AbsoluteUri;
        var key = VlcRelay.ItemKey(fileUri, Pw)!;
        state = "playing"; uri = fileUri;
        Assert.True(await Reconcile(new PlaybackLane.Pending(1, Guid.NewGuid(), key, "4242:777333", 2, key, 8)));
        Assert.True(await Reconcile(new PlaybackLane.Pending(1, Guid.NewGuid(), key, "4242:777333", 2, "", null)));
    }

    [Fact]
    public async Task SnapshotlessLibraryRecordKeepsUncertainty()
    {
        var fileUri = new Uri(Path.GetFullPath("/tmp/library/movie.mkv")).AbsoluteUri;
        var key = VlcRelay.ItemKey(fileUri, Pw)!;
        state = "playing"; uri = fileUri;
        Assert.False(await Reconcile(new PlaybackLane.Pending(1, Guid.NewGuid(), key, "4242:777333", 2)));
    }

    [Fact]
    public async Task RefusalAfterPossibleDispatchNeverSettles()
    {
        state = "playing"; uri = Relay; auth = false;
        Assert.False(await Reconcile(new PlaybackLane.Pending(1, Guid.NewGuid(), Relay, "4242:777333", 2)));
    }

    [Fact]
    public async Task UnboundPhaseOneStaysUncertainWithoutProvenAbsence()
    {
        // Interrupted launch (crash before the identity was recorded): an answering listener,
        // idle or playing, never settles an unbound startup record; only proven absence does.
        state = "stopped"; uri = null;
        Assert.False(await Reconcile(new PlaybackLane.Pending(1, Guid.NewGuid(), null, null, 1)));
        state = "playing"; uri = Relay;
        Assert.False(await Reconcile(new PlaybackLane.Pending(1, Guid.NewGuid(), null, null, 1)));
    }

    [Fact]
    public async Task BoundPhaseOneSettlesOnlyOnRecordedIdleProcess()
    {
        state = "stopped"; uri = null;
        Assert.True(await Reconcile(new PlaybackLane.Pending(1, Guid.NewGuid(), null, "4242:777333", 1)));
        state = "playing"; uri = Relay;
        Assert.False(await Reconcile(new PlaybackLane.Pending(1, Guid.NewGuid(), null, "4242:777333", 1)));
        state = "stopped"; uri = null;
        CoordinatedVlc.IncarnationProbe = _ => "9999:111222";
        Assert.False(await Reconcile(new PlaybackLane.Pending(1, Guid.NewGuid(), null, "4242:777333", 1)));
        CoordinatedVlc.IncarnationProbe = _ => "4242:777333";
    }

    [Fact]
    public async Task EntryBoundPhaseThreeSettlesOnlyOnRecordedListener()
    {
        state = "playing"; uri = Relay;
        Assert.True(await Reconcile(new PlaybackLane.Pending(1, Guid.NewGuid(), null, "4242:777333", 3)));
        CoordinatedVlc.IncarnationProbe = _ => "9999:111222";
        Assert.False(await Reconcile(new PlaybackLane.Pending(1, Guid.NewGuid(), null, "4242:777333", 3)));
        // An unauthenticated (refused) answer never settles, and table sampling alone (no
        // listener answering) never settles either.
        CoordinatedVlc.IncarnationProbe = _ => "4242:777333";
        auth = false;
        Assert.False(await Reconcile(new PlaybackLane.Pending(1, Guid.NewGuid(), null, "4242:777333", 3)));
        auth = true;
    }
}
