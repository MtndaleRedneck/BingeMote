using System.Text.Json;
using BingeMoteHelper;
using Xunit;

public class SystemMediaTests
{
    private sealed class Fake : ISystemMedia
    {
        public SystemSession? Now;
        public readonly List<string> Calls = [];
        public Task<SystemSession?> Current(string? preferredApp) => Task.FromResult(Now);
        public Task<bool> Play(SystemSession s) { Calls.Add("play"); return Task.FromResult(true); }
        public Task<bool> Pause(SystemSession s) { Calls.Add("pause"); return Task.FromResult(true); }
        public Task<bool> Seek(SystemSession s, TimeSpan p) { Calls.Add("seek " + (int)p.TotalSeconds); return Task.FromResult(true); }
        public void Fullscreen() => Calls.Add("fullscreen");
    }

    private static SystemSession Video(bool playing, bool canSeek = true) =>
        new("browser", "A video", "A channel", playing, TimeSpan.FromSeconds(100), TimeSpan.FromSeconds(600), canSeek);

    private static (int, string) Closed => VlcRelay.Unreachable;

    private static (int, string) Vlc(string state) => (200, "{\"state\":\"" + state + "\",\"volume\":128}");

    [Fact]
    public async Task VlcKeepsPriorityWhilePlaying()
    {
        var router = new SystemMediaRouter(new Fake { Now = Video(true) });
        Assert.Null(await router.Choose(Vlc("playing")));
        Assert.NotNull(await router.Choose(Vlc("paused")));
        Assert.NotNull(await router.Choose(Vlc("stopped")));
        Assert.NotNull(await router.Choose(Closed));
    }

    [Fact]
    public async Task WithBothPausedTheLastPlayedWins()
    {
        var fake = new Fake { Now = Video(false) };
        var router = new SystemMediaRouter(fake);
        Assert.Null(await router.Choose(Vlc("paused")));
        fake.Now = Video(true);
        await router.Choose(Vlc("paused"));
        fake.Now = Video(false);
        Assert.NotNull(await router.Choose(Vlc("paused")));
        await router.Choose(Vlc("playing"));
        Assert.Null(await router.Choose(Vlc("paused")));
    }

    [Fact]
    public async Task NothingElsePlayingLeavesVlcAlone()
    {
        var router = new SystemMediaRouter(new Fake());
        Assert.Null(await router.Choose(Closed));
        Assert.Null(await router.Command("command=pl_pause", new string('a', 64), "pause"));
    }

    [Fact]
    public void RepliesLookLikeVlc()
    {
        var s = Video(true);
        using var status = JsonDocument.Parse(SystemMediaRouter.StatusReply(s, Vlc("stopped")).body);
        Assert.Equal("playing", status.RootElement.GetProperty("state").GetString());
        Assert.Equal(100, status.RootElement.GetProperty("time").GetInt32());
        Assert.Equal(128, status.RootElement.GetProperty("volume").GetInt32());
        using var list = JsonDocument.Parse(SystemMediaRouter.PlaylistReply(s).body);
        Assert.Equal(status.RootElement.GetProperty("currentplid").GetInt64(), list.RootElement.GetProperty("itemId").GetInt64());
        Assert.Matches("^[0-9a-f]{64}$", list.RootElement.GetProperty("tapStamp").GetString()!);
    }

    [Theory]
    [InlineData("command=seek&val=%2B10s", "seek 110")]
    [InlineData("command=seek&val=+10s", "seek 110")]
    [InlineData("command=seek&val=-30s", "seek 70")]
    [InlineData("command=seek&val=-300s", "seek 0")]
    [InlineData("command=seek&val=900", "seek 600")]
    [InlineData("command=seek&val=42", "seek 42")]
    [InlineData("command=fullscreen", "fullscreen")]
    public async Task ButtonsReachThePlayer(string query, string call)
    {
        var fake = new Fake { Now = Video(true) };
        var reply = await new SystemMediaRouter(fake).Command(query, SystemMediaRouter.Stamp(fake.Now), null);
        Assert.Equal(200, reply!.Value.status);
        Assert.Equal([call], fake.Calls);
    }

    [Fact]
    public async Task PauseFollowsIntentAndStaleTapsAreNotTaken()
    {
        var fake = new Fake { Now = Video(true) };
        var router = new SystemMediaRouter(fake);
        var stamp = SystemMediaRouter.Stamp(fake.Now);
        await router.Command("command=pl_pause", stamp, "pause");
        await router.Command("command=pl_pause", stamp, "resume");
        Assert.Equal(["pause", "play"], fake.Calls);
        fake.Now = fake.Now with { Title = "Next video" };
        Assert.Null(await router.Command("command=pl_pause", stamp, "pause"));
        Assert.Equal(2, fake.Calls.Count);
    }

    [Fact]
    public async Task APlayerThatCannotSeekIgnoresTheTap()
    {
        var fake = new Fake { Now = Video(true, canSeek: false) };
        await new SystemMediaRouter(fake).Command("command=seek&val=+10s", SystemMediaRouter.Stamp(fake.Now), null);
        Assert.Empty(fake.Calls);
    }

    [Fact]
    public async Task ARefusedPasswordOrASlowVlcIsNotTakenOver()
    {
        var fake = new Fake { Now = Video(true) };
        var router = new SystemMediaRouter(fake);
        Assert.Null(await router.Choose((422, "{}")));
        Assert.Null(await router.Choose((504, "{}")));
        Assert.NotNull(await router.Choose(Closed));
        Assert.NotNull(await router.Choose((504, "{}")));
        Assert.Null(await router.Choose((422, "{}")));
    }

    [Fact]
    public async Task ThePcRemembersWhoPlayedWithoutThePhoneLooking()
    {
        var fake = new Fake { Now = Video(true) };
        var router = new SystemMediaRouter(fake);
        await router.Observe(() => Task.FromResult(Vlc("paused")));
        fake.Now = Video(false);
        Assert.NotNull(await router.Choose(Vlc("paused")));
        await router.Observe(() => Task.FromResult(Vlc("playing")));
        Assert.Null(await router.Choose(Vlc("paused")));
    }

    [Fact]
    public async Task ASlowBackgroundLookDoesNotOverwriteANewerPhoneRead()
    {
        var fake = new Fake { Now = Video(true) };
        var router = new SystemMediaRouter(fake);
        await router.Observe(async () => { await router.Choose(Vlc("playing")); return Vlc("paused"); });
        fake.Now = Video(false);
        Assert.Null(await router.Choose(Vlc("paused")));
    }
}
