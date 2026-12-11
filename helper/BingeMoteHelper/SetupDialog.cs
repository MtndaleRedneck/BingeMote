namespace BingeMoteHelper;

/// <summary>The first-run setup prompt, kept as its own entry point so the firewall setup and
/// the dialog-capture harness keep their call sites. This is exactly the shared ConfirmDialog
/// ask with Continue as the default button (Enter means Continue: this prompt STARTS setup).
/// BM-only file: Zephyr inlines the same call in its firewall setup.</summary>
internal static class SetupDialog
{
    public static bool Ask(IWin32Window? owner) =>
        ConfirmDialog.Ask(owner!,
            "Windows will ask for permission once. Click Yes so your phone can find this PC.",
            "Continue", defaultYes: true);
}
