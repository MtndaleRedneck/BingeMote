using Xunit;

namespace BingeMoteHelper.Tests;

[Collection("ProgramState")]
public class VlcSetupTests : IDisposable
{
    private readonly string _dir = Path.Combine(Path.GetTempPath(), "vlc-setup-contract-" + Guid.NewGuid().ToString("N"));
    private string VlcrcPath => Path.Combine(_dir, "vlc", "vlcrc");

    public VlcSetupTests()
    {
        Directory.CreateDirectory(Path.GetDirectoryName(VlcrcPath)!);
        VlcSetupContractFixture.Start(_dir);
    }

    public void Dispose()
    {
        VlcSetupContractFixture.Stop();
        try { Directory.Delete(_dir, true); } catch { }
    }

    private void WriteVlcrc(params string[] lines) => File.WriteAllLines(VlcrcPath, lines);

    [Fact]
    public void UnchangedSettingsAreANoOpNotAPendingWrite()
    {
        const string password = "fixture-password-1";
        WriteVlcrc("extraintf=http", "http-host=127.0.0.1", "http-password=" + password);
        var before = File.ReadAllBytes(VlcrcPath);
        Assert.True(VlcSetupContractFixture.Finish(password));
        Assert.False(VlcSetup.Pending);
        Assert.Equal(before, File.ReadAllBytes(VlcrcPath));
    }

    [Fact]
    public void ReusingThePasswordAlsoEnsuresInterfaceAndBind()
    {
        const string password = "fixture-password-1";
        WriteVlcrc("http-password=" + password);
        Assert.False(VlcSetup.Configured);
        Assert.True(VlcSetupContractFixture.Finish(password));
        Assert.Equal("http", VlcSetup.ReadVlcrcValue("extraintf"));
        Assert.Equal("127.0.0.1", VlcSetup.ReadVlcrcValue("http-host"));
        Assert.False(VlcSetup.Pending);
        Assert.True(VlcSetup.Configured);
    }

    [Fact]
    public void SetupAttestationUsesOneConfigAndDoesNotReturnPasswordWhenUnverified()
    {
        const string password = "fixture-password-1";
        WriteVlcrc("extraintf=http", "http-host=127.0.0.1", "http-password=" + password, "http-port=8188");
        var ready = VlcSetup.SetupAttestation();
        Assert.True(ready.configured);
        Assert.False(ready.pending);
        Assert.Equal(password, ready.password);
        Assert.Equal(8188, ready.port);

        WriteVlcrc("http-password=" + password);
        var incomplete = VlcSetup.SetupAttestation();
        Assert.False(incomplete.configured);
        Assert.Null(incomplete.password);
    }

    [Fact]
    public void UnreadableConfigCannotAttestSetup()
    {
        Directory.CreateDirectory(VlcrcPath);
        VlcSetupContractFixture.AssertUnreadable();
    }
    [Fact]
    public void FreshClosedSetupLandsAndReportsConfigured()
    {
        Assert.False(File.Exists(VlcrcPath));
        Assert.True(VlcSetupContractFixture.Finish("fixture-password-new"));
        var ready = VlcSetup.SetupAttestation();
        Assert.True(ready.configured);
        Assert.False(ready.pending);
        Assert.Equal("fixture-password-new", ready.password);
    }

    [Fact]
    public void RunningVlcDefersFreshSetupAndProtectsTheOwedPassword()
    {
        VlcSetupContractFixture.SetVlcRunning(true);
        Assert.False(VlcSetupContractFixture.Finish("fixture-password-first"));
        Assert.False(File.Exists(VlcrcPath));
        var first = VlcSetup.SetupAttestation();
        Assert.False(first.configured);
        Assert.True(first.pending);
        Assert.False(VlcSetupContractFixture.Finish("fixture-password-other"));
        Assert.False(File.Exists(VlcrcPath));
        Assert.True(VlcSetup.SetupAttestation().pending);
        VlcSetupContractFixture.SetVlcRunning(false);
        Assert.True(VlcSetupContractFixture.Finish("fixture-password-first"));
        Assert.Equal("fixture-password-first", VlcSetup.SetupAttestation().password);
    }

    [Fact]
    public void DifferentAppliedPasswordHasAnExplicitProductDisposition()
    {
        const string oldPassword = "fixture-password-applied";
        const string asked = "fixture-password-requested";
        WriteVlcrc("extraintf=http", "http-host=127.0.0.1", "http-password=" + oldPassword);
        var expected = VlcSetupContractFixture.ExplicitFinishMayReplaceDifferentAppliedPassword;
        Assert.Equal(expected, VlcSetupContractFixture.Finish(asked));
        var result = VlcSetup.SetupAttestation();
        Assert.True(result.configured);
        Assert.False(result.pending);
        Assert.Equal(expected ? asked : oldPassword, result.password);
    }

}
