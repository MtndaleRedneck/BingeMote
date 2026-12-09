using System.Runtime.InteropServices;

namespace BingeMoteHelper;

/// <summary>
/// Windows power state around movie sessions. Two pieces:
/// - Display tracking + WakeDisplay: while the PC's screen is dark, the FIRST tap of any
///   button only brings the screen back - the tap's own action is swallowed.
///   Display on/off arrives as GUID_CONSOLE_DISPLAY_STATE power notifications on
///   the hidden window; unknown (helper just started) counts as dark, the fail-safe
///   direction, so an uncertain tap can never fire blind.
/// - A session hold: while a video is loaded in VLC (playing or paused) and VLC's window
///   is not minimized, keep the PC itself awake (never the display). A paused movie no
///   longer lets the laptop fall fully asleep and lock. The screen still turns off on its
///   own timer, the hold drops the moment the video stops, VLC closes or is minimized, and
///   the owner's power settings are never touched. Documented limits: lid close, the power
///   button and Start > Sleep still sleep the laptop, and the screensaver still runs.
/// </summary>
internal static class PowerWake
{
    [DllImport("kernel32.dll")]
    private static extern uint SetThreadExecutionState(uint esFlags);

    private const uint ES_CONTINUOUS = 0x80000000;
    private const uint ES_SYSTEM_REQUIRED = 0x00000001;
    private const uint ES_DISPLAY_REQUIRED = 0x00000002;

    internal enum MonitorState { Unknown, Off, On, Dimmed }

    private static readonly object Gate = new();
    private static bool _desired;
    private static bool _applied;
    private static volatile MonitorState _monitor = MonitorState.Unknown;
    private static SynchronizationContext? _ui;

    /// <summary>Test visibility into the session hold's desired state.</summary>
    internal static bool HoldingForVlc { get { lock (Gate) return _desired; } }

    /// <summary>Latest display state from the power notification.</summary>
    internal static MonitorState Monitor => _monitor;

    /// <summary>Dark, or not yet known (fail-safe): the first tap wakes only. Only a real
    /// GUID_CONSOLE_DISPLAY_STATE notification ever marks the display On - WakeDisplay never
    /// does. A wake that failed to turn the screen on therefore stays dark, and the next tap
    /// simply wakes again; no tap's action can slip through on an assumed On.</summary>
    internal static bool DisplayDarkOrUnknown => _monitor != MonitorState.On;

    /// <summary>The window's power-notification callback feeds this - the only source
    /// that may mark the display On.</summary>
    internal static void NoteMonitorState(uint raw)
    {
        _monitor = raw switch
        {
            0 => MonitorState.Off,
            1 => MonitorState.On,
            2 => MonitorState.Dimmed,
            _ => MonitorState.Unknown,
        };
    }

    /// <summary>Bring the screen back if its idle timer shut it off. One-shot only:
    /// without ES_CONTINUOUS the call resets the idle timers and leaves the session
    /// hold below untouched, so the screen can still turn off again normally.</summary>
    public static void WakeDisplay()
    {
        // One-shot timer reset only. The display state itself stays whatever the power
        // notifications last reported - if the screen does not actually come back, this
        // changes nothing and the next tap tries again.
        try { SetThreadExecutionState(ES_SYSTEM_REQUIRED | ES_DISPLAY_REQUIRED); } catch { }
    }

    // A tap or gesture that lands while the screen is dark is consumed whole - the first
    // touch only wakes. Continuous input (touchpad / scroll) has no explicit gesture end
    // in the protocol, so the swallow extends with each swallowed frame: a drag is eaten
    // to its end, and only 400ms of quiet hands control back. Discrete presses are gated
    // on the dark check alone, so the next press after the wake works normally.
    private static DateTime _swallowUntil = DateTime.MinValue;

    /// <summary>Touchpad moves, scrolls and zooms. True means the frame was consumed
    /// (screen woken if it was dark) and must not be injected.</summary>
    public static bool ShouldSwallowContinuous()
    {
        lock (Gate)
        {
            if (DisplayDarkOrUnknown)
            {
                WakeDisplay();
                _swallowUntil = DateTime.UtcNow.AddMilliseconds(400);
                return true;
            }
            if (DateTime.UtcNow < _swallowUntil)
            {
                _swallowUntil = DateTime.UtcNow.AddMilliseconds(400);
                return true;
            }
            return false;
        }
    }

    /// <summary>Clicks, keys and volume. True means the press was consumed (screen woken)
    /// and must not be injected.</summary>
    public static bool ShouldSwallowDiscrete()
    {
        lock (Gate) return ShouldSwallowDiscreteLocked();
    }

    private static bool ShouldSwallowDiscreteLocked()
    {
        if (!DisplayDarkOrUnknown) return false;
        WakeDisplay();
        return true;
    }

    // Presses the wake swallowed, per owner (the phone's pairing token, the same on the live connection and on HTTP)
    // and button. Only these are matched: the release that belongs to a swallowed press is consumed too, so the wake
    // tap never reaches the PC as a lone button-up (a lone right-up opens a context menu). Nothing else is tracked.
    private static readonly Dictionary<string, HashSet<string>> SwallowedDowns = new();

    /// <summary>Wire button name to the button the mouse layer uses ("right", anything else is left).</summary>
    internal static string NormalizeButton(string? button) => button == "right" ? "right" : "left";

    /// <summary>A mouse button frame from one phone. True means do not inject it.
    /// PRESS: swallowed while the screen is dark (the first touch only wakes), and remembered for this phone and
    /// button. A press that passes drops any older memory for the same phone and button, so nothing stale can eat
    /// a later release. RELEASE: swallowed only when it matches a press swallowed for THIS phone and this button
    /// (one match, then forgotten); every other release, including the release of a press that was delivered before
    /// the display went dark, always reaches the mouse. Other phones and the other button are never affected.</summary>
    public static bool ShouldSwallowButton(string owner, string? button, bool down)
    {
        var key = NormalizeButton(button);
        lock (Gate)
        {
            if (down)
            {
                if (ShouldSwallowDiscreteLocked())
                {
                    if (!SwallowedDowns.TryGetValue(owner, out var set)) SwallowedDowns[owner] = set = new HashSet<string>();
                    set.Add(key);
                    return true;
                }
                ForgetLocked(owner, key);
                return false;
            }
            return ForgetLocked(owner, key);
        }
    }

    private static bool ForgetLocked(string owner, string key)
    {
        if (!SwallowedDowns.TryGetValue(owner, out var set) || !set.Remove(key)) return false;
        if (set.Count == 0) SwallowedDowns.Remove(owner);
        return true;
    }

    /// <summary>Test fixtures only: forget every remembered swallowed press.</summary>
    internal static void ForgetSwallowedButtonsForTests() { lock (Gate) SwallowedDowns.Clear(); }

    /// <summary>Test observation only: how many (phone, button) swallowed presses are remembered right now.</summary>
    internal static int SwallowedButtonCountForTests { get { lock (Gate) return SwallowedDowns.Values.Sum(x => x.Count); } }

    /// <summary>The hidden window's thread owns every ES_CONTINUOUS transition. Windows
    /// execution state is per-thread, so a hold set on one thread cannot be released from
    /// another - calling this from the listener's pool threads marshals to the UI thread.
    /// Called once from the window's constructor.</summary>
    public static void BindUi(SynchronizationContext ui) { lock (Gate) _ui = ui; }

    /// <summary>Sync the session hold to the keep-awake condition.</summary>
    public static void SyncToVlc(bool vlcPlayingPausedVisible)
    {
        lock (Gate) _desired = vlcPlayingPausedVisible;
        ApplyHold();
    }

    /// <summary>Drop the hold outright (real exit), so the normal sleep timer applies.</summary>
    public static void Release()
    {
        lock (Gate) _desired = false;
        ApplyHold();
    }

    private static bool _noUiLogged;

    private static void ApplyHold()
    {
        SynchronizationContext? ui;
        lock (Gate) ui = _ui;
        if (ui == null)
        {
            // No owning thread: the hold never engages (fail-safe). Applying here would
            // set per-thread state on a pool thread that can never release it reliably.
            lock (Gate)
            {
                if (!_noUiLogged) { _noUiLogged = true; Program.Log("Keep-awake hold disabled: no UI thread bound."); }
            }
            return;
        }
        if (SynchronizationContext.Current != ui)
        {
            ui.Post(_ => ApplyHoldCore(), null);
            return;
        }
        ApplyHoldCore();
    }

    private static void ApplyHoldCore()
    {
        bool want;
        lock (Gate) want = _desired;
        // _applied is the last state the API CONFIRMED, never an assumption: on a failed
        // call it stays put, so the next 10s sync tick retries (acquire AND release) -
        // a failed release must not pretend the hold is gone while Windows still holds it.
        if (want == _applied) return;
        uint prev;
        // SYSTEM only, never DISPLAY: the screen may turn off, the PC may not sleep.
        try { prev = SetThreadExecutionState(want ? ES_CONTINUOUS | ES_SYSTEM_REQUIRED : ES_CONTINUOUS); }
        catch { prev = 0; }
        if (prev == 0)
        {
            Program.Log("Keep-awake hold " + (want ? "acquire" : "release") +
                " FAILED (SetThreadExecutionState returned 0); confirmed state stays " +
                (_applied ? "HELD" : "NOT HELD") + " and the next sync retries.");
            return;
        }
        lock (Gate) _applied = want;
    }
}
