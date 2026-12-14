using System.Text.Json;
using Xunit;

namespace BingeMoteHelper.Tests;

internal static class VlcSetupContractFixture
{
    internal static void Start(string root)
    {
        Program.RedirectDataDirForTests(Path.Combine(root, "state"));
        VlcSetup.VlcDirOverride = Path.Combine(root, "vlc");
        VlcSetup.ResetPendingForTests();
        VlcSetup.VlcRunningForTests = () => false;
    }

    internal static void Stop()
    {
        VlcSetup.ResetPendingForTests();
        VlcSetup.VlcRunningForTests = null;
        VlcSetup.VlcDirOverride = null;
        Program.ResetDataDirForTests();
    }

    internal static bool Finish(string password)
    {
        using var result = JsonDocument.Parse(VlcSetup.WriteVlcrc(password));
        return result.RootElement.GetProperty("ok").GetBoolean();
    }

    internal static void SetVlcRunning(bool running) => VlcSetup.VlcRunningForTests = () => running;

    // Existing product behavior, not an assertion that these policies should converge.
    internal const bool ExplicitFinishMayReplaceDifferentAppliedPassword = true;

    internal static void AssertUnreadable() =>
        Assert.Throws<VlcSetup.VlcrcUnreadableException>(() => VlcSetup.SetupAttestation());
}
