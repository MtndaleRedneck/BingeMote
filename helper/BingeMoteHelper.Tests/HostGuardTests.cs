using System.Net;
using Xunit;

namespace BingeMoteHelper.Tests;

public class HostGuardTests
{
    [Theory]
    [InlineData("192.168.1.5:8492", "192.168.1.5")]
    [InlineData("192.168.1.5", "192.168.1.5")]
    [InlineData("[fd00::1]:8492", "fd00::1")]
    [InlineData("[fe80::a:b:c:d]", "fe80::a:b:c:d")]
    [InlineData("fd00::1", "fd00")]          // unbracketed IPv6 with no port is not a valid authority host; fail-closed is fine
    [InlineData("localhost:8492", "localhost")]
    [InlineData("DESKTOP-ABC:8492", "DESKTOP-ABC")]
    [InlineData("", "")]
    public void HostNameFromHeader_ParsesAuthority(string header, string expected)
    {
        Assert.Equal(expected, HttpServer.HostNameFromHeader(header));
    }

    [Fact]
    public void BracketedIpv6WithPort_PassesTheIpLiteralCheck()
    {
        Assert.True(IPAddress.TryParse(HttpServer.HostNameFromHeader("[fd12:3456::1]:8492"), out _));
    }
}
