using System.Runtime.InteropServices;

namespace BingeMoteHelper;

/// <summary>Plays mouse and keyboard input back into Windows with SendInput.</summary>
internal static class InputSender
{
    [DllImport("user32.dll", SetLastError = true)]
    private static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);

    [DllImport("user32.dll")]
    private static extern bool SetProcessDPIAware();

    private const uint INPUT_MOUSE = 0;
    private const uint INPUT_KEYBOARD = 1;
    private const uint MOUSEEVENTF_MOVE = 0x0001;
    private const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
    private const uint MOUSEEVENTF_LEFTUP = 0x0004;
    private const uint MOUSEEVENTF_RIGHTDOWN = 0x0008;
    private const uint MOUSEEVENTF_RIGHTUP = 0x0010;
    private const uint MOUSEEVENTF_WHEEL = 0x0800;
    private const uint KEYEVENTF_UNICODE = 0x0004;
    private const uint KEYEVENTF_KEYUP = 0x0002;
    private const ushort VK_CONTROL = 0x11;
    private const ushort VK_RETURN = 0x0D;

    [StructLayout(LayoutKind.Sequential)]
    private struct INPUT { public uint type; public INPUTUNION U; }

    [StructLayout(LayoutKind.Explicit)]
    private struct INPUTUNION
    {
        [FieldOffset(0)] public MOUSEINPUT mi;
        [FieldOffset(0)] public KEYBDINPUT ki;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct MOUSEINPUT { public int dx; public int dy; public uint mouseData; public uint dwFlags; public uint time; public IntPtr dwExtraInfo; }

    [StructLayout(LayoutKind.Sequential)]
    private struct KEYBDINPUT { public ushort wVk; public ushort wScan; public uint dwFlags; public uint time; public IntPtr dwExtraInfo; }

    // Two phones can tap at the same instant; keep one gesture's SendInput calls together.
    private static readonly object Gate = new();

    // SendInput returns how many inputs it actually played; a short count means Windows
    // did not play the batch. Surface that once per episode instead of freezing silently:
    // true = not played, false = played again. The count is all we know - no cause claimed.
    public static event Action<bool>? BlockedStateChanged;
    private static bool _blocked;
    /// <summary>Current blocked state, so a late-created window can replay the notice.</summary>
    public static bool IsBlocked => _blocked;

    private static void Send(params INPUT[] inputs)
    {
        var sent = SendInput((uint)inputs.Length, inputs, Marshal.SizeOf<INPUT>());
        var blocked = sent < inputs.Length;
#if BLOCK_NOTICE_HOOK
        // CI-only: pretend Windows rejected the whole batch (sent=0 keeps the log's
        // counts exact) so the notice path can be tested.
        if (File.Exists(Path.Combine(Program.DataDir, "fake-block"))) { sent = 0; blocked = true; }
#endif
        if (blocked != _blocked)
        {
            _blocked = blocked;
            // Observed fact only: how many inputs Windows accepted. No cause is claimed.
            Program.Log(blocked
                ? $"Input could not be sent: SendInput played {sent} of {inputs.Length} inputs."
                : "Input is being sent again.");
            BlockedStateChanged?.Invoke(blocked);
        }
    }

    private static INPUT Mouse(uint flags, int dx = 0, int dy = 0, uint data = 0) =>
        new() { type = INPUT_MOUSE, U = new INPUTUNION { mi = new MOUSEINPUT { dx = dx, dy = dy, dwFlags = flags, mouseData = data } } };

    private static INPUT KeyVk(ushort vk, bool up) =>
        new() { type = INPUT_KEYBOARD, U = new INPUTUNION { ki = new KEYBDINPUT { wVk = vk, dwFlags = up ? KEYEVENTF_KEYUP : 0 } } };

    private static INPUT KeyChar(char c, bool up) =>
        new() { type = INPUT_KEYBOARD, U = new INPUTUNION { ki = new KEYBDINPUT { wScan = c, dwFlags = KEYEVENTF_UNICODE | (up ? KEYEVENTF_KEYUP : 0) } } };

    // Sub-pixel remainder: rounding each batch on its own threw the fraction away,
    // so slow moves at 1x speed could round down to nothing. Carry the fraction
    // into the next batch instead.
    private static float _fracX, _fracY;

    public static void Move(float dx, float dy)
    {
        lock (Gate)
        {
            _fracX += dx; _fracY += dy;
            var ix = (int)Math.Round(_fracX); var iy = (int)Math.Round(_fracY);
            _fracX -= ix; _fracY -= iy;
            if (ix != 0 || iy != 0) Send(Mouse(MOUSEEVENTF_MOVE, ix, iy));
        }
    }

    /// <summary>Test seam only: when set, button events go here instead of the real mouse. Null in production.</summary>
    internal static Action<string, bool>? ButtonSink;

    public static void Button(string button, bool down)
    {
        if (ButtonSink is { } sink) { sink(button, down); return; }
        var flags = button == "right"
            ? (down ? MOUSEEVENTF_RIGHTDOWN : MOUSEEVENTF_RIGHTUP)
            : (down ? MOUSEEVENTF_LEFTDOWN : MOUSEEVENTF_LEFTUP);
        lock (Gate) Send(Mouse(flags));
    }

    // Slow scrolls and pinches lost their leftover fraction when each request rounded on
    // its own; carry it into the next request, like Move does.
    private static float _fracWheel, _fracZoom;

    public static void Scroll(float dy)
    {
        // Windows wheel units: 120 per notch. Positive = up.
        lock (Gate)
        {
            _fracWheel += dy * 8;
            var w = (int)MathF.Truncate(_fracWheel);
            _fracWheel -= w;
            if (w != 0) Send(Mouse(MOUSEEVENTF_WHEEL, data: (uint)w));
        }
    }

    public static void Zoom(float delta)
    {
        // Ctrl+wheel is what most apps treat as zoom.
        lock (Gate)
        {
            _fracZoom += delta * 40;
            var w = (int)MathF.Truncate(_fracZoom);
            _fracZoom -= w;
            if (w == 0) return;
            Send(KeyVk(VK_CONTROL, false));
            Send(Mouse(MOUSEEVENTF_WHEEL, data: (uint)w));
            Send(KeyVk(VK_CONTROL, true));
        }
    }

    public static void TypeText(string text)
    {
        if (text.Length > 2000) text = text[..2000];
        lock (Gate)
        {
            foreach (var c in text)
            {
                if (c == '\r') continue;
                if (c == '\n') { Send(KeyVk(VK_RETURN, false), KeyVk(VK_RETURN, true)); continue; } // Enter submits; a line break helps no search box
                if (char.IsHighSurrogate(c) || char.IsLowSurrogate(c)) continue; // plain text only
                Send(KeyChar(c, false), KeyChar(c, true));
            }
        }
    }

    public static void NamedKey(string key)
    {
        var vk = key switch
        {
            "enter" => (ushort)0x0D,
            "backspace" => (ushort)0x08,
            "escape" => (ushort)0x1B,
            "space" => (ushort)0x20,
            "tab" => (ushort)0x09,
            "up" => (ushort)0x26,
            "down" => (ushort)0x28,
            "left" => (ushort)0x25,
            "right" => (ushort)0x27,
            "f" => (ushort)0x46,
            _ => (ushort)0,
        };
        if (vk == 0) return;
        lock (Gate) Send(KeyVk(vk, false), KeyVk(vk, true));
    }
}
