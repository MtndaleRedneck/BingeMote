using System.Text.Json;

namespace BingeMoteHelper;

/** Single wire contract. The adapter owns any file reads and write/migration state. */
internal static class VlcSetupStatus
{
    internal static async Task<(int status, string body)> Reply<TUnreadable>(
        Func<(bool configured, bool pending, string? password, int port)> read,
        Func<int, string, Task<int>> probe) where TUnreadable : IOException
    {
        try
        {
            var snapshot = read();
            var vlcAuth = "unprobed";
            if (snapshot.configured && !snapshot.pending && snapshot.password is { Length: > 0 } password)
                vlcAuth = MapProbeAuth(await probe(snapshot.port, password));
            return (200, JsonSerializer.Serialize(new { configured = snapshot.configured, pending = snapshot.pending, vlcAuth }));
        }
        catch (TUnreadable)
        {
            return (503, "{\"ok\":false}");
        }
    }

    /// <summary>Only a confirmed no-answer is closed. Other responses are unverified.</summary>
    internal static string MapProbeAuth(int code) => code switch
    {
        200 => "ok",
        401 => "stale",
        0 => "closed",
        _ => "unprobed",
    };
}
