#if WINDOW_SHOT_HOOK
namespace BingeMoteHelper;

internal static partial class DialogCapture
{
    static partial void CaptureAppDialogs(Form owner, Action<string, Action> capture) =>
        capture("setup", () => SetupDialog.Ask(owner));

    static partial void CheckAppDialog(string name, Form dlg)
    {
        // Enter continues setup. Only destructive prompts default to Cancel.
        if (name == "setup" && (dlg.AcceptButton == dlg.CancelButton || dlg.ActiveControl != (Control?)dlg.AcceptButton))
            throw new Exception("Setup prompt lost its Continue default: Enter must mean Continue");
    }
}
#endif
