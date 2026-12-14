using System.Text.Json;
using Xunit;

namespace BingeMoteHelper.Tests;

public class VlcSetupStatusWireTests
{
    private sealed class Unreadable : IOException { }

    [Theory]
    [InlineData(200, "ok")]
    [InlineData(401, "stale")]
    [InlineData(0, "closed")]
    [InlineData(503, "unprobed")]
    public async Task ReadySnapshotProbesExactlyItsOwnPortAndPassword(int status, string expected)
    {
        int reads = 0, probes = 0;
        var result = await VlcSetupStatus.Reply<Unreadable>(() => { reads++; return (true, false, "fixture", 8180); },
            (port, password) => { probes++; Assert.Equal(8180, port); Assert.Equal("fixture", password); return Task.FromResult(status); });
        Assert.Equal(1, reads);
        Assert.Equal(1, probes);
        Assert.Equal(200, result.status);
        using var json = JsonDocument.Parse(result.body);
        Assert.True(json.RootElement.GetProperty("configured").GetBoolean());
        Assert.False(json.RootElement.GetProperty("pending").GetBoolean());
        Assert.Equal(expected, json.RootElement.GetProperty("vlcAuth").GetString());
        Assert.False(json.RootElement.TryGetProperty("password", out _));
    }

    [Fact]
    public async Task UnreadableAndPendingNeverProbe()
    {
        static Task<int> Unexpected(int port, string password) => throw new InvalidOperationException("Unexpected probe");
        var unreadable = await VlcSetupStatus.Reply<Unreadable>(() => throw new Unreadable(), Unexpected);
        Assert.Equal(503, unreadable.status);
        Assert.Equal("{\"ok\":false}", unreadable.body);
        var pending = await VlcSetupStatus.Reply<Unreadable>(() => (false, true, null, 8080), Unexpected);
        using var json = JsonDocument.Parse(pending.body);
        Assert.True(json.RootElement.GetProperty("pending").GetBoolean());
        Assert.False(json.RootElement.GetProperty("configured").GetBoolean());
        Assert.Equal("unprobed", json.RootElement.GetProperty("vlcAuth").GetString());
    }
}
