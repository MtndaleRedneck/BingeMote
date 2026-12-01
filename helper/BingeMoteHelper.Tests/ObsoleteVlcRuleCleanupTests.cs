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
        Assert.False(FirewallSetup.IsObsoleteVlcRuleName("BingeMote VLC")); // pre-journal legacy rule: removed by name via IsLegacyVlcRuleCandidate, not the journal path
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
        // retired names would make pre-1.11.0 journals unreadable and the cleanup never run.
        Assert.Contains("BingeMote VLC Private", FirewallSetup.JournalableNames);
        Assert.Contains("BingeMote VLC Public LocalSubnet", FirewallSetup.JournalableNames);
        Assert.DoesNotContain(FirewallSetup.ExpectedRules, r => r.Name == "BingeMote VLC Private" || r.Name == "BingeMote VLC Public LocalSubnet");
    }
}

public class LegacyVlcRuleCleanupTests
{
    [Fact]
    public void ExactlyTheLegacyShapeIsACandidate()
    {
        Assert.True(FirewallSetup.IsLegacyVlcRuleCandidate("BingeMote VLC", "Inbound", "Allow", "C:\\Program Files\\VideoLAN\\VLC\\vlc.exe"));
        Assert.True(FirewallSetup.IsLegacyVlcRuleCandidate("BingeMote VLC", "Inbound", "Allow", "C:\\tools\\VLC.EXE")); // case-insensitive program match
    }

    [Fact]
    public void AnythingElseIsLeftAlone()
    {
        Assert.False(FirewallSetup.IsLegacyVlcRuleCandidate("BingeMote VLC", "Outbound", "Allow", "C:\\Program Files\\VideoLAN\\VLC\\vlc.exe"));
        Assert.False(FirewallSetup.IsLegacyVlcRuleCandidate("BingeMote VLC", "Inbound", "Block", "C:\\Program Files\\VideoLAN\\VLC\\vlc.exe"));
        Assert.False(FirewallSetup.IsLegacyVlcRuleCandidate("BingeMote VLC", "Inbound", "Allow", "%ProgramFiles%\\VideoLAN\\VLC\\vlc.exe")); // variable references do not count
        Assert.False(FirewallSetup.IsLegacyVlcRuleCandidate("BingeMote VLC", "Inbound", "Allow", "C:\\Windows\\System32\\svchost.exe"));
        Assert.False(FirewallSetup.IsLegacyVlcRuleCandidate("BingeMote VLC", "Inbound", "Allow", "C:\\tools\\vlc.exe.old")); // contains but does not END in \vlc.exe
        Assert.False(FirewallSetup.IsLegacyVlcRuleCandidate("BingeMote VLC", "Inbound", "Allow", "vlc.exe")); // bare name, no path separator
        Assert.False(FirewallSetup.IsLegacyVlcRuleCandidate("BingeMote VLC Private", "Inbound", "Allow", "C:\\Program Files\\VideoLAN\\VLC\\vlc.exe")); // journaled name: the journal path owns it
        Assert.False(FirewallSetup.IsLegacyVlcRuleCandidate("BingeMote VLC ", "Inbound", "Allow", "C:\\Program Files\\VideoLAN\\VLC\\vlc.exe")); // trailing space: no fuzzy match
        Assert.False(FirewallSetup.IsLegacyVlcRuleCandidate("BingeMote VLC", "Inbound", "Allow", ""));
    }

    [Fact]
    public void LegacyNameIsNotAJournalCandidateAndNotAnExpectedRule()
    {
        Assert.DoesNotContain(FirewallSetup.JournalableNames, n => n == "BingeMote VLC"); // pre-journal: nothing to journal
        Assert.DoesNotContain(FirewallSetup.ExpectedRules, r => r.Name == "BingeMote VLC"); // and this build never creates it
    }
}

public class RuleKeySafetyTests
{
    [Fact]
    public void PlainKeysAreAccepted()
    {
        Assert.True(FirewallSetup.IsSafeRuleKey("{4A5C2E10-9C3B-4D2E-8F11-2E6B9A1C77D0}"));
        Assert.True(FirewallSetup.IsSafeRuleKey("BingeMote-TCP-8490-Private"));
    }

    [Fact]
    public void AnythingThatCouldBreakTheCommandStringIsRejected()
    {
        Assert.False(FirewallSetup.IsSafeRuleKey("x' ; Remove-NetFirewallRule -Name 'y"));
        Assert.False(FirewallSetup.IsSafeRuleKey("a b"));
        Assert.False(FirewallSetup.IsSafeRuleKey("a|b"));
        Assert.False(FirewallSetup.IsSafeRuleKey("a;b"));
        Assert.False(FirewallSetup.IsSafeRuleKey(""));
        Assert.False(FirewallSetup.IsSafeRuleKey(new string('k', 129)));
    }
}
