using Xunit;

namespace BingeMoteHelper.Tests;

/// <summary>Ownership matrix through the app adapter using synthetic descriptors, without touching machine state.</summary>
public class UrlAclOwnershipTests
{
    private const string User = "S-1-5-21-100-200-300-1001";

    [Fact]
    public void ExactUserGrantIsOurs()
    {
        Assert.Equal(FirewallSetup.AclOwnership.Ours,
            FirewallSetup.ClassifySddl("D:(A;;GX;;;" + User + ")", User));
    }

    [Fact]
    public void SidPrefixCollisionIsForeign()
    {
        Assert.Equal(FirewallSetup.AclOwnership.Foreign,
            FirewallSetup.ClassifySddl("D:(A;;GX;;;S-1-5-21-100-200-300-10012)", User));
    }

    [Fact]
    public void MultiAceContainingUserIsForeign()
    {
        Assert.Equal(FirewallSetup.AclOwnership.Foreign,
            FirewallSetup.ClassifySddl("D:(A;;GX;;;BA)(A;;GX;;;" + User + ")", User));
    }

    [Fact]
    public void EveryonePlusAnotherAceIsForeign()
    {
        Assert.Equal(FirewallSetup.AclOwnership.Foreign,
            FirewallSetup.ClassifySddl("D:(A;;GX;;;WD)(A;;GX;;;" + User + ")", User));
    }

    [Fact]
    public void DenyEveryoneIsForeign()
    {
        Assert.Equal(FirewallSetup.AclOwnership.Foreign,
            FirewallSetup.ClassifySddl("D:(D;;GX;;;WD)", User));
    }

    [Fact]
    public void LegacyEveryoneGrantIsLegacy()
    {
        Assert.Equal(FirewallSetup.AclOwnership.Legacy,
            FirewallSetup.ClassifySddl("D:(A;;GX;;;WD)", User));
    }

    [Fact]
    public void SystemGrantIsForeign()
    {
        Assert.Equal(FirewallSetup.AclOwnership.Foreign,
            FirewallSetup.ClassifySddl("D:(A;;GX;;;SY)", User));
    }

    [Fact]
    public void UnparsableIsForeign()
    {
        Assert.Equal(FirewallSetup.AclOwnership.Foreign,
            FirewallSetup.ClassifySddl("not-an-sddl", User));
    }

    [Fact]
    public void EmptyIsForeign()
    {
        Assert.Equal(FirewallSetup.AclOwnership.Foreign, FirewallSetup.ClassifySddl(null, User));
        Assert.Equal(FirewallSetup.AclOwnership.Foreign, FirewallSetup.ClassifySddl("", User));
    }

    [Fact]
    public void AliasesNormalizeToSameDescriptor()
    {
        Assert.Equal(
            FirewallSetup.ClassifySddl("D:(A;;GX;;;S-1-1-0)", User),
            FirewallSetup.ClassifySddl("D:(A;;GX;;;WD)", User));
    }
}
