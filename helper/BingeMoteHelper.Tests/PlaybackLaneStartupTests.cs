using System.Text.Json;
using PlaybackCoordination;
using Xunit;

namespace BingeMoteHelper.Tests;

// Production-path regression for the coordinated cold-start fix: the actual library-request
// identity (VlcRelay.ItemKey over a real file URI) driven through admission warm and cold,
// negative identity shapes, receiver-change refusal, and explicit-phase reconciliation.
// Lane-level: no VLC process and no Windows listener table; native proof is CI e2e.
public class PlaybackLaneStartupTests
{
    private static readonly PlaybackLane.Result Ok = new(200, "{\"ok\":true}", true);
    private const string Pw = "fixture";
    private const string RelayKey = "http://127.0.0.1:8099/m/0123456789abcdef0123456789abcdef";

    private static string NewRoot()
    {
        var d = Path.Combine(Path.GetTempPath(), "lane-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(d);
        return d;
    }

    private static string LibraryIntent()
    {
        var file = Path.Combine(Path.GetTempPath(), "pc library", "Movie Night (2024) [1080p].mkv");
        Directory.CreateDirectory(Path.GetDirectoryName(file)!);
        if (!File.Exists(file)) File.WriteAllText(file, "x");
        var uri = new Uri(Path.GetFullPath(file)).AbsoluteUri;
        var key = VlcRelay.ItemKey(uri, Pw);
        Assert.NotNull(key);
        Assert.StartsWith("hmac256:", key);
        Assert.DoesNotContain(file, key);
        return key!;
    }

    [Fact]
    public async Task WarmLibraryIntentAdmittedJournaledAndSettled()
    {
        var intent = LibraryIntent();
        var root = NewRoot();
        string? duringPlay = null;
        var result = await PlaybackLane.Run(8099, (scope, ct) => scope.StartupThenPlayback(
            startup: (_, mark) => Task.FromResult(Ok),
            verify: _ => Task.FromResult<string?>("4242:777333"),
            expectedRelay: intent,
            play: _ => { duringPlay = File.ReadAllText(Path.Combine(root, "loopback-8099.pending")); return Task.FromResult(Ok); }),
            (_, _) => Task.FromResult(false), testRoot: root);
        Assert.Equal(200, result.Status);
        Assert.NotNull(duringPlay);
        using var doc = JsonDocument.Parse(duringPlay!);
        Assert.Equal(intent, doc.RootElement.GetProperty("ExpectedRelay").GetString());
        Assert.Equal("4242:777333", doc.RootElement.GetProperty("Incarnation").GetString());
        Assert.Equal(2, doc.RootElement.GetProperty("Phase").GetInt32());
        Assert.False(File.Exists(Path.Combine(root, "loopback-8099.pending")));
    }

    [Fact]
    public async Task ColdLibraryIntentAdmittedAfterJournaledStartup()
    {
        var intent = LibraryIntent();
        var root = NewRoot();
        string? startupJournal = null;
        var result = await PlaybackLane.Run(8099, (scope, ct) => scope.StartupThenPlayback(
            startup: (_, mark) => { startupJournal = File.ReadAllText(Path.Combine(root, "loopback-8099.pending")); return Task.FromResult(Ok); },
            verify: _ => Task.FromResult<string?>("4242:777333"),
            expectedRelay: intent,
            play: _ => Task.FromResult(Ok)),
            (_, _) => Task.FromResult(false), testRoot: root);
        Assert.Equal(200, result.Status);
        Assert.NotNull(startupJournal);
        Assert.Equal(1, JsonDocument.Parse(startupJournal!).RootElement.GetProperty("Phase").GetInt32());
        Assert.False(File.Exists(Path.Combine(root, "loopback-8099.pending")));
    }

    [Theory]
    [InlineData("file:///etc/passwd")]
    [InlineData("http://evil.example/m/0123456789abcdef0123456789abcdef")]
    [InlineData("hmac256:zz3456789abcdef0123456789abcdef")]
    [InlineData("hmac256:0123456789abcdef0123456789abcde")]
    public async Task BogusIdentityShapesRejected(string bad)
    {
        var result = await PlaybackLane.Run(8099, (scope, ct) => scope.StartupThenPlayback(
            startup: (_, mark) => Task.FromResult(Ok),
            verify: _ => Task.FromResult<string?>("4242:777333"),
            expectedRelay: bad,
            play: _ => Task.FromResult(Ok)),
            (_, _) => Task.FromResult(false), testRoot: NewRoot());
        Assert.Equal(503, result.Status);
    }

    [Fact]
    public async Task RawFileUriIdentityRejected()
    {
        var raw = new Uri(Path.GetFullPath("/tmp/library/movie.mkv")).AbsoluteUri;
        var result = await PlaybackLane.Run(8099, (scope, ct) => scope.StartupThenPlayback(
            startup: (_, mark) => Task.FromResult(Ok),
            verify: _ => Task.FromResult<string?>("4242:777333"),
            expectedRelay: raw,
            play: _ => Task.FromResult(Ok)),
            (_, _) => Task.FromResult(false), testRoot: NewRoot());
        Assert.Equal(503, result.Status);
    }

    [Fact]
    public async Task RelayUrlIdentityStillAdmitted()
    {
        var result = await PlaybackLane.Run(8099, (scope, ct) => scope.StartupThenPlayback(
            startup: (_, mark) => Task.FromResult(Ok),
            verify: _ => Task.FromResult<string?>("4242:777333"),
            expectedRelay: RelayKey,
            play: _ => Task.FromResult(Ok)),
            (_, _) => Task.FromResult(false), testRoot: NewRoot());
        Assert.Equal(200, result.Status);
    }

    [Fact]
    public async Task ReceiverChangeBetweenVerifyAndPlayRefusesWithoutPlay()
    {
        var calls = 0; var played = false;
        var result = await PlaybackLane.Run(8099, (scope, ct) => scope.StartupThenPlayback(
            startup: (_, mark) => Task.FromResult(Ok),
            verify: _ => Task.FromResult<string?>(++calls == 1 ? "4242:777333" : "4242:888444"),
            expectedRelay: RelayKey,
            play: _ => { played = true; return Task.FromResult(Ok); }),
            (_, _) => Task.FromResult(false), testRoot: NewRoot());
        Assert.Equal(503, result.Status);
        Assert.Contains("startup receiver changed", result.Body);
        Assert.False(played);
    }

    [Fact]
    public async Task StartupLeftoverReconcilesByExplicitPhaseOnly()
    {
        var root = NewRoot();
        var journal = Path.Combine(root, "loopback-8099.pending");
        await File.WriteAllTextAsync(journal, JsonSerializer.Serialize(new PlaybackLane.Pending(1, Guid.NewGuid(), null, null, 1)));
        PlaybackLane.Pending? seen = null;
        var result = await PlaybackLane.Run(8099, (scope, ct) => Task.FromResult(Ok),
            (pending, _) => { seen = pending; return Task.FromResult(true); }, testRoot: root);
        Assert.Equal(200, result.Status);
        Assert.NotNull(seen);
        Assert.Equal(1, seen!.Phase);
        Assert.False(File.Exists(journal));
    }

    [Fact]
    public async Task AmbiguousStartupLeftoverKeepsLaneClosedAndJournaled()
    {
        var root = NewRoot();
        var journal = Path.Combine(root, "loopback-8099.pending");
        await File.WriteAllTextAsync(journal, JsonSerializer.Serialize(new PlaybackLane.Pending(1, Guid.NewGuid(), null, null, 1)));
        var result = await PlaybackLane.Run(8099, (scope, ct) => Task.FromResult(Ok),
            (_, _) => Task.FromResult(false), testRoot: root);
        Assert.Equal(503, result.Status);
        Assert.True(File.Exists(journal));
    }

    [Fact]
    public async Task LegacyPhaselessBoundRecordAccepted()
    {
        var root = NewRoot();
        var journal = Path.Combine(root, "loopback-8099.pending");
        await File.WriteAllTextAsync(journal, "{\"Version\":1,\"Operation\":\"" + Guid.NewGuid() + "\",\"ExpectedRelay\":\"" + RelayKey + "\",\"Incarnation\":\"4242:777333\"}");
        PlaybackLane.Pending? seen = null;
        await PlaybackLane.Run(8099, (scope, ct) => Task.FromResult(Ok),
            (pending, _) => { seen = pending; return Task.FromResult(true); }, testRoot: root);
        Assert.NotNull(seen);
        Assert.Equal(0, seen!.Phase);
    }

    [Fact]
    public async Task StreamDispatchJournalsNoBeforeSnapshot()
    {
        // The ordinary phone-stream route keeps its previously valid recovery: no snapshot is
        // journaled, so reconciliation uses the exact relay seen on the verified incarnation.
        var root = NewRoot();
        string? journal = null;
        var result = await PlaybackLane.Run(8099, (scope, ct) => scope.Dispatch("4242:777333", RelayKey, _ =>
            { journal = File.ReadAllText(Path.Combine(root, "loopback-8099.pending")); return Task.FromResult(Ok); }),
            (_, _) => Task.FromResult(false), testRoot: root);
        Assert.Equal(200, result.Status);
        Assert.NotNull(journal);
        using var doc = JsonDocument.Parse(journal!);
        Assert.Equal(2, doc.RootElement.GetProperty("Phase").GetInt32());
        Assert.Equal(JsonValueKind.Null, doc.RootElement.GetProperty("PreviousKey").ValueKind);
    }
}
