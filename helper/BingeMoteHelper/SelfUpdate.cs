using System.Diagnostics;
using System.Net.Http;
using System.Security.Cryptography;

namespace BingeMoteHelper;

/// <summary>
/// Downloads the installer for an available update, checks it against the release's
/// SHA-256, then hands it to Windows. Only GitHub hosts are followed. Nothing installs
/// on its own: the installer still shows and Windows asks for permission once.
/// </summary>
internal static class SelfUpdate
{
    private static readonly HttpClient Http = new(new HttpClientHandler { AllowAutoRedirect = false });

    /// <summary>Live download facts for the window: bytes so far, total when the server
    /// says it, and the average speed since the download started.</summary>
    internal readonly record struct DownloadProgress(long Got, long Total, double BytesPerSec);

    /// <summary>Fetch the installer to the temp folder and verify its SHA-256 (a release
    /// without a digest is refused outright). Returns the local path; throws on any failure. A download that
    /// stalls for 60 seconds is canceled so the button never sits on "Downloading..." forever.
    /// Slow connections may take as long as they need: only silence counts. The watchdog's
    /// updating marker stays fresh for the whole download, so a long download followed by
    /// the install never looks like two separate gaps to the watchdog.</summary>
    public static async Task<string> Download(string version, string exeUrl, string? sha256, IProgress<DownloadProgress>? progress = null)
    {
        // Zephyr round-5: no verified checksum, no execute - an undigested release asset is
        // refused outright instead of being run unverified.
        if (string.IsNullOrWhiteSpace(sha256))
            throw new InvalidOperationException("The release has no SHA-256 digest; the download was not started.");
        using var stall = new CancellationTokenSource(TimeSpan.FromSeconds(60));
        var current = exeUrl;
        var markerWritten = false;
        var downloaded = false;
        void RefreshMarker()
        {
            try { File.WriteAllText(Program.UpdatingMarkerPath, DateTime.UtcNow.ToString("O")); markerWritten = true; } catch { }
        }
        try
        {
            // The download can run many minutes on a slow connection; the marker tells the
            // watchdog an update is in progress from the first byte, not only from the
            // installer's start.
            RefreshMarker();
            for (var hops = 0; ; hops++)
            {
                if (!UpdateDownloadPolicy.IsTrusted(current))
                    throw new InvalidOperationException("The download address was not trusted.");
                using var req = new HttpRequestMessage(HttpMethod.Get, current);
                req.Headers.UserAgent.ParseAdd("BingeMotePC");
                using var resp = await Http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, stall.Token);
                var code = (int)resp.StatusCode;
                if (code is >= 300 and < 400)
                {
                    var loc = resp.Headers.Location ?? throw new InvalidOperationException("The download could not start.");
                    current = new Uri(new Uri(current), loc).ToString();
                    if (hops >= 5) throw new InvalidOperationException("The download redirected too many times.");
                    continue;
                }
                resp.EnsureSuccessStatusCode();
                // Keep the verified installer in its own download directory.
                var dest = Path.Combine(Path.GetTempPath(), "bm-update-" + Guid.NewGuid().ToString("N"),
                    "BingeMote-PC-" + version + ".exe");
                Directory.CreateDirectory(Path.GetDirectoryName(dest)!);
                var total = resp.Content.Headers.ContentLength ?? -1;
                var clock = Stopwatch.StartNew();
                var lastMarkerRefresh = clock.Elapsed;
                Program.Log("Update " + version + " download started (" + (total > 0 ? (total / 1048576.0).ToString("0.0") + " MB" : "size unknown") + ").");
                await using (var fs = File.Create(dest))
                {
                    await using var src = await resp.Content.ReadAsStreamAsync(stall.Token);
                    var buf = new byte[64 * 1024];
                    long got = 0;
                    int n;
                    while ((n = await src.ReadAsync(buf, stall.Token)) > 0)
                    {
                        await fs.WriteAsync(buf.AsMemory(0, n), stall.Token);
                        got += n;
                        // Every arrived chunk proves the download is alive: the 60 seconds only
                        // ever count silence.
                        stall.CancelAfter(TimeSpan.FromSeconds(60));
                        if (clock.Elapsed - lastMarkerRefresh > TimeSpan.FromSeconds(30))
                        {
                            RefreshMarker();
                            lastMarkerRefresh = clock.Elapsed;
                        }
                        var secs = Math.Max(clock.Elapsed.TotalSeconds, 0.001);
                        progress?.Report(new DownloadProgress(got, total, got / secs));
                    }
                }
                clock.Stop();
                Program.Log("Update " + version + " downloaded: " + ((double)(total > 0 ? total : new FileInfo(dest).Length) / 1048576.0).ToString("0.0")
                    + " MB in " + (long)clock.Elapsed.TotalSeconds + " s ("
                    + FormatSpeed(new FileInfo(dest).Length / Math.Max(clock.Elapsed.TotalSeconds, 0.001)) + " average).");
                if (sha256 != null)
                {
                    var checkClock = Stopwatch.StartNew();
                    using var sha = SHA256.Create();
                    await using var rs = File.OpenRead(dest);
                    var hex = Convert.ToHexString(await sha.ComputeHashAsync(rs)).ToLowerInvariant();
                    checkClock.Stop();
                    Program.Log("Update " + version + " checked against the release's SHA-256 in " + (long)checkClock.Elapsed.TotalSeconds + " s.");
                    if (!hex.Equals(sha256, StringComparison.OrdinalIgnoreCase))
                    {
                        try { File.Delete(dest); } catch { }
                        throw new InvalidOperationException("The download did not match the release's SHA-256.");
                    }
                }
                downloaded = true;
                return dest;
            }
        }
        finally
        {
            // A download that never reached the installer must not leave a fresh marker behind:
            // no install is running, so the watchdog owes this app its normal attention. A
            // finished download hands the marker to LaunchAndQuit, which writes it again.
            if (markerWritten && !downloaded)
                try { File.Delete(Program.UpdatingMarkerPath); } catch { }
        }
    }

    /// <summary>"850 KB/s" or "2.4 MB/s".</summary>
    internal static string FormatSpeed(double bytesPerSec) =>
        bytesPerSec >= 1048576.0 ? (bytesPerSec / 1048576.0).ToString("0.0") + " MB/s"
        : Math.Max(bytesPerSec / 1024.0, 1).ToString("0") + " KB/s";

    /// <summary>Open the verified installer and quit so it can replace the executable.</summary>
    public static void LaunchAndQuit(string path, int quitDelayMs = 0)
    {
        Program.Log("Starting the downloaded installer; the installer writes update-install.log.");
        // The per-app watchdog owns the marker's lifetime.
        try { File.WriteAllText(Program.UpdatingMarkerPath, DateTime.UtcNow.ToString("O")); } catch { }
        Process.Start(new ProcessStartInfo(path)
        {
            UseShellExecute = true,
            Arguments = "/VERYSILENT /SUPPRESSMSGBOXES /NORESTART /CLOSEAPPLICATIONS /LOG=\"" + Path.Combine(Program.DataDir, "update-install.log") + "\"",
        });
        if (quitDelayMs <= 0) { System.Windows.Forms.Application.Exit(); return; }
        var timer = new System.Windows.Forms.Timer { Interval = quitDelayMs };
        timer.Tick += (_, _) => { timer.Stop(); timer.Dispose(); System.Windows.Forms.Application.Exit(); };
        timer.Start();
    }
}
