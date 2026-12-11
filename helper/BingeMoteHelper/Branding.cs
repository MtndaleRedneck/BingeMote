namespace BingeMoteHelper;

/// <summary>App-specific identity the shared code needs: the window title and the feedback
/// targets (this app's own GitHub issues and feedback form). Intentionally per-app, like
/// Program.cs (policy class diverged); the shared dialogs read everything here.</summary>
internal static class Branding
{
    internal const string AppName = "BingeMote";
    internal const string ShortAppName = "BingeMote";
    internal const string GetStartedUrl = "https://mtndaleredneck.github.io/BingeMote/";
    internal const string RepoIssues = "https://github.com/MtndaleRedneck/BingeMote/issues/new";
    private const string BugFormUrl = "https://docs.google.com/forms/d/e/1FAIpQLSeD1ytVTxoA0GgftLr5wSu2kZm1yxRwCHcOV4Pb100Lm6hLcQ/viewform";
    private const string EntryMessage = "entry.1980878269";   // Your message
    private const string EntrySentFrom = "entry.857472167";  // Sent from
    private const string EntryOs = "entry.2017214675";       // Windows version
    private const string EntryAppVer = "entry.446486963";    // App version

    internal static string FormUrl(string msg, string version, string os) =>
        BugFormUrl +
        "?" + EntryMessage + "=" + Uri.EscapeDataString(msg) +
        "&" + EntrySentFrom + "=" + Uri.EscapeDataString("PC") +
        "&" + EntryOs + "=" + Uri.EscapeDataString(os) +
        "&" + EntryAppVer + "=" + Uri.EscapeDataString(version);

    internal static string IssueUrl(string msg, string version, string os)
    {
        var title = "Feedback: " + (msg.Length <= 60 ? msg : msg.Substring(0, 57) + "...");
        // Trim the message, never the body: the version lines always survive a long report.
        string Body(string m) => m + "\n\n" + AppName + " PC version: " + version + "\nWindows version: " + os;
        var url = RepoIssues + "?title=" + Uri.EscapeDataString(title) + "&body=" + Uri.EscapeDataString(Body(msg));
        while (url.Length > 8000 && msg.Length > 280)
        {
            msg = msg.Substring(0, msg.Length / 2).Trim();
            url = RepoIssues + "?title=" + Uri.EscapeDataString(title) + "&body=" + Uri.EscapeDataString(Body(msg));
        }
        return url;
    }
}
