using BingeMoteHelper;
using Xunit;

namespace BingeMoteHelper.Tests;

public class UpdateDownloadPolicyTests
{
    [Theory]
    [InlineData("https://github.com/example/example/releases/download/example", true)]
    [InlineData("https://release-assets.githubusercontent.com/example", true)]
    [InlineData("http://github.com/example", false)]
    [InlineData("https://example.test/example", false)]
    [InlineData("https://github.com:444/example", false)]
    [InlineData("/example", false)]
    public void AcceptsOnlyVerifiedAssetOrigins(string candidate, bool allowed)
        => Assert.Equal(allowed, UpdateDownloadPolicy.IsTrusted(candidate));
}
