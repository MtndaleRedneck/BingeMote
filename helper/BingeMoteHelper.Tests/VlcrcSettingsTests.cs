using BingeMoteHelper;
using Xunit;

namespace BingeMoteHelper.Tests;

public class VlcrcSettingsTests
{
    [Theory]
    [InlineData("rc:http", true)]
    [InlineData("luahttp,rc", true)]
    [InlineData("rc http", true)]
    [InlineData("httpx", false)]
    public void RecognizesOnlySupportedWebInterfaces(string value, bool expected)
        => Assert.Equal(expected, VlcrcSettings.WebInterfaceEnabled(value));

    [Fact] public void ReadingAndEditingPreserveUnrelatedSettings()
    {
        var lines = new List<string> { " # extraintf=old", " another=keep" };
        Assert.Null(VlcrcSettings.FindValue(lines, "extraintf"));
        VlcrcSettings.Upsert(lines, "extraintf", VlcrcSettings.MergeValue("rc", "http"));
        Assert.Equal("rc,http", VlcrcSettings.FindValue(lines, "extraintf"));
        Assert.Equal("keep", VlcrcSettings.FindValue(lines, "another"));
    }
}
