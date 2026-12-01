using BingeMoteHelper;
using Xunit;

namespace BingeMoteHelper.Tests;

public class ObsoleteVlcRuleCleanupTests
{
    [Fact]
    public void ExactlyTheTwoRetiredVlcRuleNamesAreCleanupCandidates()
    {
        Assert.True(FirewallSetup.IsObsoleteVlcRuleName("BingeMote VLC Private"));
        Assert.True(FirewallSetup.IsObsoleteVlcRuleName("BingeMote VLC Public LocalSubnet"));
    }

    [Fact]
    public void NothingElseIsACleanupCandidate()
    {
        Assert.False(FirewallSetup.IsObsoleteVlcRuleName("BingeMote VLC")); // pre-journal legacy rule: never read, never removed
        Assert.False(FirewallSetup.IsObsoleteVlcRuleName(Program.RuleTcpPrivate));
        Assert.False(FirewallSetup.IsObsoleteVlcRuleName(Program.RuleUdpPrivate));
        Assert.False(FirewallSetup.IsObsoleteVlcRuleName(Program.RuleTcpPublic));
        Assert.False(FirewallSetup.IsObsoleteVlcRuleName(Program.RuleUdpPublic));
        Assert.False(FirewallSetup.IsObsoleteVlcRuleName(""));
        Assert.False(FirewallSetup.IsObsoleteVlcRuleName("BingeMote VLC Private ")); // trailing space: no fuzzy match
    }

    [Fact]
    public void RetiredVlcNamesStayJournalableSoOldJournalsRemainReadable()
    {
        // Lifecycle.cs validates journaled entries against JournalableNames; dropping the
        // retired names would make pre-1.10.1 journals unreadable and the cleanup never run.
        Assert.Contains("BingeMote VLC Private", FirewallSetup.JournalableNames);
        Assert.Contains("BingeMote VLC Public LocalSubnet", FirewallSetup.JournalableNames);
        Assert.DoesNotContain(FirewallSetup.ExpectedRules, r => r.Name == "BingeMote VLC Private" || r.Name == "BingeMote VLC Public LocalSubnet");
    }
}
