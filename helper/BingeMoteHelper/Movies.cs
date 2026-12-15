// Movies: let the phone browse the configured movies folder and start a movie even when
// VLC is not running yet. Paths are jailed to the configured folder, and only common
// video files can be launched.
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Text.Json;

namespace BingeMoteHelper;

internal static class Movies
{
    private static readonly HashSet<string> VideoExt = new(StringComparer.OrdinalIgnoreCase)
        { ".mkv", ".mp4", ".m4v", ".avi", ".mov", ".wmv", ".ts", ".mpg", ".mpeg", ".webm", ".flv", ".m2ts" };

    // File Explorer's ordering: "Episode 2" before "Episode 10".
    [System.Runtime.InteropServices.DllImport("shlwapi.dll", CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
    private static extern int StrCmpLogicalW(string a, string b);
    private static readonly Comparer<string> Natural = Comparer<string>.Create(StrCmpLogicalW);

    // "$RECYCLE.BIN" and "System Volume Information" are not movies folders.
    private static bool VisibleDir(string d) =>
        (new DirectoryInfo(d).Attributes & (FileAttributes.Hidden | FileAttributes.System)) == 0;

    /// <summary>Resolve a folder-relative path, refusing anything outside the movies folder.</summary>
    private static string? Jail(string root, string rel)
    {
        if (root.Length == 0) return null;
        try
        {
            var fullRoot = Path.GetFullPath(root).TrimEnd(Path.DirectorySeparatorChar) + Path.DirectorySeparatorChar;
            var full = Path.GetFullPath(Path.Combine(fullRoot, rel.Replace('/', Path.DirectorySeparatorChar)));
            if (!full.StartsWith(fullRoot, StringComparison.OrdinalIgnoreCase)) return null;
            return full;
        }
        catch { return null; }
    }

    /// <summary>List one level of the movies folder (folders first, then video files).</summary>
    public static string List(string root, string rel)
    {
        if (root.Length == 0) return Error(400, "no movies folder", "Pick a movies folder first in the phone app's Settings.");
        var dir = Jail(root, rel);
        if (dir == null || !Directory.Exists(dir)) return Error(404, "not found", "That folder does not exist on the PC.");
        var entries = new List<object>();
        foreach (var d in Directory.GetDirectories(dir).Where(VisibleDir).OrderBy(d => Path.GetFileName(d), Natural))
            entries.Add(new { name = Path.GetFileName(d), dir = true });
        foreach (var f in Directory.GetFiles(dir).OrderBy(f => Path.GetFileName(f), Natural))
            if (VideoExt.Contains(Path.GetExtension(f)))
                entries.Add(new { name = Path.GetFileName(f), dir = false });
        var fullRoot = Path.GetFullPath(root).TrimEnd(Path.DirectorySeparatorChar) + Path.DirectorySeparatorChar;
        var atRoot = string.Equals(Path.GetFullPath(dir).TrimEnd(Path.DirectorySeparatorChar) + Path.DirectorySeparatorChar,
            fullRoot, StringComparison.OrdinalIgnoreCase);
        return JsonSerializer.Serialize(new { path = rel, atRoot, entries });
    }

    /// <summary>List subfolders of any folder (drives when path is empty) so the phone can
    /// pick the movies folder with VLC closed. Folder names only, never files, read-only.</summary>
    public static string Browse(string path)
    {
        try
        {
            if (path.Length == 0)
            {
                var drives = new List<object>();
                foreach (var d in DriveInfo.GetDrives())
                    if (d.IsReady && (d.DriveType == DriveType.Fixed || d.DriveType == DriveType.Removable))
                        drives.Add(new { name = d.Name, dir = true });
                return JsonSerializer.Serialize(new { path = "", entries = drives });
            }
            // A bare drive letter ("C:") is drive-relative on Windows, not the root; mean the root.
            if (path.Length == 2 && char.IsLetter(path[0]) && path[1] == ':') path += "\\";
            // Local drives only (fixed or a removable USB stick), drive-rooted ("C:\..."):
            // no UNC shares (a token holder must not reach the network) and no relative paths.
            if (path.Length < 3 || !char.IsLetter(path[0]) || path[1] != ':' || (path[2] != '\\' && path[2] != '/'))
                return Error(404, "not found", "That folder does not exist on the PC.");
            var letter = char.ToUpperInvariant(path[0]);
            var localDrive = false;
            foreach (var d in DriveInfo.GetDrives())
                if ((d.DriveType == DriveType.Fixed || d.DriveType == DriveType.Removable)
                    && char.ToUpperInvariant(d.Name[0]) == letter) { localDrive = true; break; }
            if (!localDrive) return Error(404, "not found", "That folder does not exist on the PC.");
            var full = Path.GetFullPath(path);
            if (!Directory.Exists(full)) return Error(404, "not found", "That folder does not exist on the PC.");
            var entries = new List<object>();
            foreach (var d in Directory.GetDirectories(full).Where(VisibleDir).OrderBy(d => Path.GetFileName(d), Natural))
            {
                var name = Path.GetFileName(d);
                entries.Add(new { name = name.Length == 0 ? d : name, dir = true });
            }
            return JsonSerializer.Serialize(new { path = full, entries });
        }
        catch (UnauthorizedAccessException) { return Error(404, "not found", "Windows won't let BingeMote look in that folder."); }
        catch (Exception) { return Error(404, "not found", "That folder does not exist on the PC."); }
    }

    /// <summary>Start VLC with the chosen file and the web interface the app expects.</summary>
    public static async Task<PlaybackCoordination.PlaybackLane.Result> Play(string root, string rel, int httpPort, string httpPassword, bool fullscreen, IPAddress bindTo, bool? resume)
    {
        PlaybackCoordination.PlaybackLane.Result Fail(int code, string error, string detail) => CoordinatedVlc.NotSent(400, Error(code, error, detail));
        var file = Jail(root, rel);
        if (file == null || !File.Exists(file)) return Fail(404, "not found", "That file does not exist on the PC.");
        if (!VideoExt.Contains(Path.GetExtension(file))) return Fail(400, "not a video", "That file is not a video.");
        var vlc = FindVlc();
        if (vlc == null) return Fail(404, "vlc not found", "VLC does not seem to be installed on this PC (looked in the usual places).");
        // A saved place from last time: ask first (the phone shows Resume / Start over).
        if (resume == null)
        {
            var ask = ResumeTracker.Ask(file);
            if (ask != null)
                return CoordinatedVlc.NotSent(200, JsonSerializer.Serialize(new { ask = new { position = ask.Value.position, length = ask.Value.length } }));
        }

        return await CoordinatedVlc.Run(httpPort, httpPassword, async (scope, ct) =>
        {
            var incarnation = CoordinatedVlc.Incarnation(httpPort);
            var live = await VlcRelay.Forward(httpPort, httpPassword, new("status.json", ""), ct);
            if (live.status == 422) return CoordinatedVlc.NotSent(live.status, live.body);
            if (incarnation == null && live.status == 200)
                return CoordinatedVlc.NotSent(503, "{\"error\":\"VLC listener identity unavailable\"}");
            // The pre-dispatch baseline is captured in the startup phase, bound to the receiver
            // readiness proved - never from the entry snapshot, which can name a dead instance.
            CoordinatedVlc.Item? before = null;
            // The dispatch intent is journaled before any side effect: the item key derives from
            // the file and password only, so it is computable up front.
            var playUri = new Uri(Path.GetFullPath(file)).AbsoluteUri;
            var playKey = VlcRelay.ItemKey(playUri, httpPassword);
            if (playKey == null) return PlaybackCoordination.PlaybackLane.Unavailable;
            // The verify step publishes the post-start receiver here so the play phase binds the
            // verified identity, never the pre-start capture (which is null on a cold start).
            // readyAs binds readiness evidence to the same receiver verify must reproduce.
            string? verified = null;
            string? readyAs = null;
            string? launchedAs = null;
            return await scope.StartupThenPlayback(async (deadline, markLaunched) =>
            {
                // Startup phase: a bare launch only from a COLD admission (an entry-bound,
                // phase-3 record stays read-only) and only on PROVEN absence (relay unreachable
                // AND no vlc process) - an unknown identity read is never treated as absence. Readiness
                // binds the answering listener's identity into readyAs; verify must reproduce the
                // same receiver before the play dispatch. A later admission observes the journaled
                // record and never replays it.
                var launched = false;
                for (;;)
                {
                    deadline.ThrowIfCancellationRequested();
                    var st = await VlcRelay.Forward(httpPort, httpPassword, new VlcRelay.Checked("status.json", ""), deadline);
                    // A refusal after a possible dispatch never settles the journal; it stays for
                    // observation while the typed refusal still reaches the caller.
                    if (st.status == 422) return new PlaybackCoordination.PlaybackLane.Result(st.status, st.body, false);
                    if (st.status == 200)
                    {
                        // Two consecutive identical identity reads close the window where the
                        // listener swaps between the 200 and the read; verify then binds readyAs.
                        readyAs = CoordinatedVlc.Incarnation(httpPort);
                        // Live readiness must match the recorded launched process when a launch
                        // occurred; otherwise any answering listener's identity binds.
                        if (readyAs != null && (launchedAs == null || readyAs == launchedAs) &&
                            CoordinatedVlc.Incarnation(httpPort) == readyAs)
                            return CoordinatedVlc.NotSent(200, "{\"ok\":true}");
                    }
                    if (!launched && incarnation == null && st.body.Contains("vlc unreachable") && CoordinatedVlc.Incarnation(httpPort) == null &&
                        Process.GetProcessesByName("vlc").Length == 0)
                    {
                        launched = true;
                        deadline.ThrowIfCancellationRequested();
                        var startPsi = new ProcessStartInfo { FileName = vlc, UseShellExecute = false };
                        startPsi.ArgumentList.Add("--extraintf=http");
                        startPsi.ArgumentList.Add("--http-host=" + BindAddress(bindTo));
                        startPsi.ArgumentList.Add("--http-port=" + httpPort);
                        startPsi.ArgumentList.Add("--http-password=" + httpPassword);
                        startPsi.ArgumentList.Add("--one-instance");
                        startPsi.ArgumentList.Add("--qt-continue=0");
                        try
                        {
                            using var shell = Process.Start(startPsi);
                            // Bind the startup record to the launched process the instant the
                            // launch takes effect, so recovery settles only against it.
                            if (shell == null)
                                // A start without a handle can still have spawned: stop here, before
                                // file dispatch, rather than fall through as if nothing happened.
                                return PlaybackCoordination.PlaybackLane.Unavailable;
                            if (shell != null)
                            {
                                launchedAs = CoordinatedVlc.ProcessIdentity(shell);
                                // A launch whose identity was NOT durably recorded stops here, before
                                // file dispatch: the startup record cannot prove what happened.
                                if (!markLaunched(launchedAs)) return PlaybackCoordination.PlaybackLane.Unavailable;
                            }
                        }
                        catch (Exception) { return Fail(500, "launch failed", "VLC could not be started on this PC."); }
                    }
                    await Task.Delay(250, deadline);
                }
            },
            deadline =>
            {
                var cur = CoordinatedVlc.Incarnation(httpPort);
                return Task.FromResult(verified = cur != null && cur == readyAs ? cur : null);
            },
            playKey,
            entryIncarnation: incarnation,
            baseline: async ct =>
            {
                // The authenticated observation is read from the VERIFIED receiver, after
                // verification and before the playback journal record is created; a failed read
                // is a missing observation (null), never a confirmed empty.
                var observed = await CoordinatedVlc.ReadItem(httpPort, httpPassword, ct);
                if (observed == null) return null;
                before = observed;
                return (observed is { Playing: true } ? observed.Key : "", observed is { Playing: true } ? observed.Id : null);
            },
            play: async deadline =>
            {
                deadline.ThrowIfCancellationRequested();
                // ArgumentList, never string concatenation: a quote in the VLC password must not
                // become extra VLC options.
                var psi = new ProcessStartInfo { FileName = vlc, UseShellExecute = false };
                psi.ArgumentList.Add(file);
                psi.ArgumentList.Add("--extraintf=http");
                psi.ArgumentList.Add("--http-host=" + BindAddress(bindTo));
                psi.ArgumentList.Add("--http-port=" + httpPort);
                psi.ArgumentList.Add("--http-password=" + httpPassword);
                // A second tap hands the file to the running VLC instead of opening another one.
                psi.ArgumentList.Add("--one-instance");
                if (fullscreen) psi.ArgumentList.Add("--fullscreen");
                // Phone-launched plays never get VLC's own "continue from last time?" prompt;
                // the phone's Resume / Start over dialog is the one place that is decided.
                psi.ArgumentList.Add("--qt-continue=0");
                if (resume == true)
                {
                    var ask = ResumeTracker.Ask(file);
                    if (ask != null) psi.ArgumentList.Add("--start-time=" + (int)ask.Value.position);
                }
                try
                {
                    if (deadline.IsCancellationRequested || verified == null || CoordinatedVlc.Incarnation(httpPort) != verified)
                        return CoordinatedVlc.NotSent(503, "{\"error\":\"VLC changed or launch expired\"}");
                    using var started = Process.Start(psi) ?? throw new InvalidOperationException("VLC launch did not start a process");
                }
                catch (Exception ex)
                {
                    return Fail(500, "launch failed", "VLC could not be started on this PC.");
                }

                if (!await CoordinatedVlc.AwaitItem(httpPort, httpPassword, playKey, before, verified, deadline))
                {
                    // Optional post-send probe, only while lane budget remains (AwaitItem returns
                    // false on deadline, so this usually skips): never extends the helper's
                    // deadline past the caller's, and a refusal here never settles the journal.
                    if (!deadline.IsCancellationRequested)
                    {
                        var refusal = await VlcRelay.Forward(httpPort, httpPassword, new VlcRelay.Checked("status.json", ""), deadline);
                        if (refusal.status == 422) return new PlaybackCoordination.PlaybackLane.Result(refusal.status, refusal.body, false);
                    }
                    return PlaybackCoordination.PlaybackLane.Unavailable;
                }
                if (resume == false) ResumeTracker.Clear(file);
                ResumeTracker.NoteLaunch(httpPort, httpPassword);
                return CoordinatedVlc.NotSent(200, "{\"ok\":true}");
            });
        }, TimeSpan.FromMilliseconds(9000));
    }

    /// <summary>VLC's web interface listens on every address, so a phone that reaches the PC
    /// over a different address (VPN off/on, IPv6, a second adapter) still finds it. Guarded by
    /// the interface password and the journaled firewall rules for vlc.exe.</summary>
    private static string BindAddress(IPAddress addr) => "0.0.0.0";

    /// <summary>A phone stream needs VLC and its web interface. If VLC is not running, start it (no file) with the same
    /// web-interface settings a file launch uses, then wait for the interface to answer. Returns null when VLC is
    /// answering, else an error body. Opening a movie already on the PC starts VLC the same way.</summary>
    internal static async Task<string?> EnsureVlcRunning(int httpPort, string httpPassword, IPAddress bindTo)
    {
        static bool Closed((int status, string body) a) => a.status != 200 && a.body.Contains("vlc unreachable");
        var probe = await VlcRelay.Forward(httpPort, httpPassword, new VlcRelay.Checked("status.json", ""));
        if (!Closed(probe)) return null;   // answering (or refusing the password): not a closed VLC
        var vlc = FindVlc();
        if (vlc == null) return Error(404, "vlc not found", "VLC does not seem to be installed on this PC (looked in the usual places).");
        {
            try
            {
                var psi = new ProcessStartInfo { FileName = vlc, UseShellExecute = false };
                psi.ArgumentList.Add("--extraintf=http");
                psi.ArgumentList.Add("--http-host=" + BindAddress(bindTo));
                psi.ArgumentList.Add("--http-port=" + httpPort);
                psi.ArgumentList.Add("--http-password=" + httpPassword);
                psi.ArgumentList.Add("--one-instance");
                psi.ArgumentList.Add("--qt-continue=0");
                Process.Start(psi);
            }
            catch (Exception ex)
            {
                Program.Log("VLC could not be started: " + ex.Message);
                return Error(500, "launch failed", "VLC could not be started on this PC.");
            }
            Program.Log("Started VLC for a phone stream.");
        }
        for (var i = 0; i < 80; i++)
        {
            await Task.Delay(250);
            var st = await VlcRelay.Forward(httpPort, httpPassword, new VlcRelay.Checked("status.json", ""));
            if (st.status == 200) return null;
        }
        return Error(504, "vlc not ready", "VLC opened but did not answer in time. Try again.");
    }

    /// <summary>Where is vlc.exe: Windows App Paths first, then the two usual install folders.</summary>
    internal static string? FindVlc()
    {
        try
        {
            using var key = Microsoft.Win32.Registry.LocalMachine.OpenSubKey(
                @"SOFTWARE\Microsoft\Windows\CurrentVersion\App Paths\vlc.exe");
            var fromReg = key?.GetValue(null) as string;
            if (fromReg != null && File.Exists(fromReg)) return fromReg;
        }
        catch { }
        foreach (var p in new[]
        {
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "VideoLAN", "VLC", "vlc.exe"),
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86), "VideoLAN", "VLC", "vlc.exe"),
        })
            if (File.Exists(p)) return p;
        return null;
    }

    private static string Error(int code, string error, string detail) =>
        JsonSerializer.Serialize(new { code, error, detail });
}
