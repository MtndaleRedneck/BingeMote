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
    private string? dispatchResult;
    private long? statusId;
    private int dispatches;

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
                {
                    if (ctx.Request.QueryString["command"] == "in_play")
                    {
                        Interlocked.Increment(ref dispatches);
                        if (dispatchResult != null) { state = "playing"; uri = dispatchResult; id++; }
                    }
                    body = state == "stopped" ? "{\"state\":\"stopped\"}" : "{\"state\":\"" + state + "\",\"currentplid\":" + (statusId ?? id) + "}";
                }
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

    private async Task<PlaybackLane.Result> DispatchStart(string item, bool relayed)
    {
        var root = Directory.CreateTempSubdirectory();
        try
        {
            return await PlaybackLane.Run(Port, (scope, ct) => VlcRelay.DispatchStart(scope, Port, Pw,
                new("status.json", "command=in_play&input=" + Uri.EscapeDataString(item)), item, relayed, ct),
                (_, _) => Task.FromResult(false), testRoot: root.FullName, testBudget: TimeSpan.FromMilliseconds(1500));
        }
        finally { root.Delete(recursive: true); }
    }

    [Fact]
    public async Task DispatchIdentityMatchesAuthenticatedPlaylistAndLegacyBodyIsUnchanged()
    {
        dispatchResult = Relay;
        var accepted = await DispatchStart(Relay, relayed: true);
        Assert.Equal(200, accepted.Status);
        Assert.True(accepted.Definitive);
        Assert.Equal("{\"state\":\"playing\",\"currentplid\":8}", accepted.Body);
        Assert.True(VlcRelay.IsTapStamp(accepted.HostedPlaybackId));
        var observed = await VlcRelay.Forward(Port, Pw, new("playlist.json", ""));
        using var current = JsonDocument.Parse(observed.body);
        Assert.Equal(accepted.HostedPlaybackId,
            VlcRelay.TapStamp("4242:777333", current.RootElement.GetProperty("uri").GetString()!,
                current.RootElement.GetProperty("itemId").GetInt64()));
        Assert.Equal(1, dispatches);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task RawSuccessCannotAcknowledgeAnUnchangedOrCrossedItem(bool crossed)
    {
        state = "playing";
        uri = Relay;
        if (crossed) { dispatchResult = Relay; statusId = id; }
        var rejected = await DispatchStart(Relay, relayed: true);
        Assert.Equal(503, rejected.Status);
        Assert.Null(rejected.HostedPlaybackId);
        Assert.Equal(1, dispatches); // bounded observation, never a repeat command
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
