using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using Windows.Media.Control;

namespace BingeMoteHelper;

/// <summary>One player Windows knows about (browser video, music app and so on).</summary>
internal sealed record SystemSession(string App, string Title, string Artist, bool Playing,
    TimeSpan Position, TimeSpan Length, bool CanSeek);

internal interface ISystemMedia
{
    /// <param name="preferredApp">Who to show when nothing is playing: the player heard last.</param>
    Task<SystemSession?> Current(string? preferredApp);
    Task<bool> Play(SystemSession session);
    Task<bool> Pause(SystemSession session);
    Task<bool> Seek(SystemSession session, TimeSpan position);
    void Fullscreen();
}

/// <summary>
/// Lets the phone's existing buttons control whatever is playing on the PC. VLC keeps priority while it
/// is playing; otherwise a playing Windows media session takes over, and with both idle the one that
/// played last wins. Answers are shaped like VLC's so the phone needs no second screen. Only phones that
/// ask for it (media=any) ever see a session.
/// </summary>
internal sealed class SystemMediaRouter(ISystemMedia media)
{
    /// <summary>The playlist id the phone sees for a session; VLC ids are never negative.</summary>
    internal const long ItemId = -2;

    private readonly object _gate = new();
    private bool _systemPlayedLast;
    private volatile bool _showingSystem;
    private string? _lastApp;
    private int _version;

    internal static string Stamp(SystemSession s) => Convert.ToHexString(SHA256.HashData(
        Encoding.UTF8.GetBytes("system\n" + s.App + "\n" + s.Title + "\n" + s.Artist))).ToLowerInvariant();

    internal static bool VlcPlaying((int status, string body) vlc) => VlcState(vlc) == "playing";

    private static string? VlcState((int status, string body) vlc)
    {
        if (vlc.status != 200) return null;
        try
        {
            using var doc = JsonDocument.Parse(vlc.body);
            return doc.RootElement.TryGetProperty("state", out var s) ? s.GetString() : null;
        }
        catch (JsonException) { return null; }
    }

    /// <summary>VLC is closed (nothing answers), as opposed to slow, failing or refusing the password.</summary>
    private static bool VlcClosed((int status, string body) vlc) => vlc == VlcRelay.Unreachable;

    private void Heard(bool system, string? app = null)
    {
        lock (_gate)
        {
            _version++;
            _systemPlayedLast = system;
            if (app != null) _lastApp = app;
        }
    }

    /// <summary>Called by the PC on its own, so which side played last does not depend on the phone looking.
    /// VLC is only asked when the answer could matter.</summary>
    internal async Task Observe(Func<Task<(int status, string body)>> vlcStatus)
    {
        int seen;
        lock (_gate) seen = _version;
        var session = await media.Current(_lastApp);
        if (session == null || (!session.Playing && !_systemPlayedLast)) return;
        var playing = VlcState(await vlcStatus()) == "playing";
        lock (_gate)
        {
            // A phone read that landed meanwhile is newer than what was just gathered.
            if (seen != _version) return;
            if (playing) Heard(system: false);
            else if (session.Playing) Heard(system: true, session.App);
        }
    }

    /// <summary>The session the phone should be showing instead of VLC, or null to leave VLC in charge.</summary>
    internal async Task<SystemSession?> Choose((int status, string body) vlc)
    {
        var state = VlcState(vlc);
        if (state == "playing") { Heard(system: false); _showingSystem = false; return null; }
        if (state == null && !VlcClosed(vlc))
        {
            // A refused password must reach the phone so it can repair it. A slow or failed answer says
            // nothing about VLC, so the phone keeps whatever it was already showing.
            if (vlc.status == 422 || !_showingSystem) return null;
        }
        var session = await media.Current(_lastApp);
        if (session != null && session.Playing) Heard(system: true, session.App);
        // Both idle: a paused VLC movie stays unless the other player ran more recently.
        else if (session != null && state == "paused" && !_systemPlayedLast) session = null;
        _showingSystem = session != null;
        return session;
    }

    internal static (int status, string body) StatusReply(SystemSession s, (int status, string body) vlc)
    {
        var volume = 256;
        if (vlc.status == 200)
        {
            try
            {
                using var doc = JsonDocument.Parse(vlc.body);
                if (doc.RootElement.TryGetProperty("volume", out var v) && v.TryGetInt32(out var n)) volume = n;
            }
            catch (JsonException) { }
        }
        var title = s.Title.Length > 0 ? s.Title : "Playing on PC";
        return (200, JsonSerializer.Serialize(new
        {
            state = s.Playing ? "playing" : "paused",
            time = (long)Math.Max(0, s.Position.TotalSeconds),
            length = (long)Math.Max(0, s.Length.TotalSeconds),
            volume,
            fullscreen = false,
            currentplid = ItemId,
            information = new { category = new { meta = new { title } } },
        }));
    }

    internal static (int status, string body) PlaylistReply(SystemSession s) =>
        (200, JsonSerializer.Serialize(new { uri = "system:" + Stamp(s)[..32], itemId = ItemId, tapStamp = Stamp(s) }));

    private static readonly Regex Seek = new(@"^command=seek&val=(?<sign>\+|-|%2B|%2D)?(?<sec>[0-9]{1,6})(?<unit>s?)$",
        RegexOptions.CultureInvariant);

    /// <summary>Run a phone button against the session it was tapped on. Returns null when the stamp is
    /// not the current session's, so the normal VLC path handles (or refuses) it.</summary>
    internal async Task<(int status, string body)?> Command(string query, string? tapStamp, string? pauseIntent)
    {
        var session = await media.Current(_lastApp);
        if (session == null || tapStamp == null || tapStamp != Stamp(session)) return null;
        if (query == "command=pl_pause")
        {
            if (pauseIntent is not ("pause" or "resume")) return (400, "{\"error\":\"invalid playback intent\"}");
            var ok = pauseIntent == "pause" ? await media.Pause(session) : await media.Play(session);
            if (!ok) return (502, "{\"error\":\"player refused\"}");
        }
        else if (query == "command=fullscreen") media.Fullscreen();
        else if (Seek.Match(query) is { Success: true } m)
        {
            // A player that cannot seek ignores the tap, like a disconnected button.
            if (session.CanSeek)
            {
                var seconds = long.Parse(m.Groups["sec"].Value, System.Globalization.CultureInfo.InvariantCulture);
                var sign = Uri.UnescapeDataString(m.Groups["sign"].Value);
                var target = sign == "+" ? session.Position.TotalSeconds + seconds
                    : sign == "-" ? session.Position.TotalSeconds - seconds : seconds;
                target = Math.Max(0, target);
                if (session.Length > TimeSpan.Zero) target = Math.Min(target, session.Length.TotalSeconds);
                await media.Seek(session, TimeSpan.FromSeconds(target));
            }
        }
        // Subtitle tracks and anything else VLC-only do nothing for other players.
        return (200, "{\"ok\":true}");
    }
}

/// <summary>Windows' system media transport controls.</summary>
internal sealed class WindowsSystemMedia : ISystemMedia
{
    private GlobalSystemMediaTransportControlsSessionManager? _manager;

    private async Task<GlobalSystemMediaTransportControlsSession?> Session(string? preferredApp)
    {
        _manager ??= await GlobalSystemMediaTransportControlsSessionManager.RequestAsync();
        static bool Other(GlobalSystemMediaTransportControlsSession s) =>
            !s.SourceAppUserModelId.Contains("vlc", StringComparison.OrdinalIgnoreCase);
        static bool Playing(GlobalSystemMediaTransportControlsSession s) =>
            s.GetPlaybackInfo().PlaybackStatus == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Playing;
        var current = _manager.GetCurrentSession();
        if (current != null && Other(current) && Playing(current)) return current;
        var others = _manager.GetSessions().Where(Other).ToList();
        return others.FirstOrDefault(Playing) ?? others.FirstOrDefault(s => s.SourceAppUserModelId == preferredApp)
            ?? (current != null && Other(current) ? current : others.FirstOrDefault());
    }

    public async Task<SystemSession?> Current(string? preferredApp)
    {
        try
        {
            var session = await Session(preferredApp);
            if (session == null) return null;
            var info = session.GetPlaybackInfo();
            var playing = info.PlaybackStatus == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Playing;
            if (!playing && info.PlaybackStatus != GlobalSystemMediaTransportControlsSessionPlaybackStatus.Paused) return null;
            var properties = await session.TryGetMediaPropertiesAsync();
            var timeline = session.GetTimelineProperties();
            var position = timeline.Position - timeline.StartTime;
            var length = timeline.EndTime - timeline.StartTime;
            // Windows reports the position as of the player's last update.
            if (playing && length > TimeSpan.Zero && timeline.LastUpdatedTime.Year > 2000)
            {
                var age = DateTimeOffset.UtcNow - timeline.LastUpdatedTime;
                if (age > TimeSpan.Zero) position += age;
                if (position > length) position = length;
            }
            return new SystemSession(session.SourceAppUserModelId, properties?.Title ?? "", properties?.Artist ?? "",
                playing, position, length, info.Controls.IsPlaybackPositionEnabled);
        }
        catch (Exception) { _manager = null; return null; } // no media service: VLC behaves as before
    }

    private static string Stamp(SystemSession s) => SystemMediaRouter.Stamp(s);

    private async Task<bool> With(SystemSession wanted, Func<GlobalSystemMediaTransportControlsSession, Task<bool>> action)
    {
        try
        {
            var session = await Session(wanted.App);
            if (session == null) return false;
            // The player can change between the tap and here: act only on the same app, title and artist.
            var now = await session.TryGetMediaPropertiesAsync();
            var same = Stamp(wanted with { App = session.SourceAppUserModelId, Title = now?.Title ?? "", Artist = now?.Artist ?? "" });
            return same == Stamp(wanted) && await action(session);
        }
        catch (Exception) { _manager = null; return false; }
    }

    public Task<bool> Play(SystemSession s) => With(s, async x => await x.TryPlayAsync());
    public Task<bool> Pause(SystemSession s) => With(s, async x => await x.TryPauseAsync());
    public Task<bool> Seek(SystemSession s, TimeSpan position) => With(s, async x =>
        await x.TryChangePlaybackPositionAsync((x.GetTimelineProperties().StartTime + position).Ticks));
    public void Fullscreen() => InputSender.NamedKey("f");
}
