using System.Diagnostics;
using System.Globalization;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace PlaybackCoordination;

// Shared on-disk protocol between the two Windows helper products. Changing the directory,
// key or record format in only one product would silently break coordination.
internal static class PlaybackLane
{
    internal sealed record Result(int Status, string Body, bool Definitive)
    {
        internal string? HostedPlaybackId { get; init; }
    }
    // Phase proves which stage wrote the record: 0 = a build before explicit phases (legacy),
    // 1 = startup, 2 = playback/relay write. Older records carry no Phase and read back as 0.
    // PreviousKey/PreviousId snapshot what was playing before a phase-2 dispatch ("" = nothing):
    // settlement requires a fresh transition, since an already-playing match proves nothing.
    // Older records carry neither and read back as null - their settlement keeps uncertainty.
    internal sealed record Pending(int Version, Guid Operation, string? ExpectedRelay, string? Incarnation, int Phase = 0,
        string? PreviousKey = null, long? PreviousId = null);
    private static readonly Regex Relay = new(@"^http://127\.0\.0\.1:[0-9]{1,5}/m/[0-9a-f]{32}$", RegexOptions.CultureInvariant);
    // The established library-item identity (VlcRelay.FilterCurrentUri): a keyed HMAC of the item,
    // never a local path. A distinct strict shape; the relay URL validation above is unchanged.
    private static readonly Regex Item = new(@"^hmac256:[0-9a-f]{32}$", RegexOptions.CultureInvariant);
    internal static bool IsRelay(string? value) => value != null && Relay.IsMatch(value);
    private static readonly Regex Incarnation = new(@"^[0-9]+:[0-9]+$", RegexOptions.CultureInvariant);
    internal static Result Unavailable => new(503, "{\"error\":\"playback temporarily unavailable\"}", false);

    internal static Task<Result> Run(int port,
        Func<Scope, CancellationToken, Task<Result>> operation,
        Func<Pending, CancellationToken, Task<bool>> reconcile,
        string? testRoot = null, TimeSpan? testBudget = null)
    {
        string root;
        if (testRoot != null) root = testRoot;
        else
        {
            if (!OperatingSystem.IsWindows()) return Task.FromResult(Unavailable);
            var local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            if (string.IsNullOrWhiteSpace(local)) return Task.FromResult(Unavailable);
            using var process = Process.GetCurrentProcess();
            root = Path.Combine(local, "PhoneVlcPlayback", "v1", process.SessionId.ToString(CultureInfo.InvariantCulture));
        }
        if (port is < 1 or > 65535) return Task.FromResult(Unavailable);
        return RunFile(root, port, operation, reconcile, testBudget ?? TimeSpan.FromMilliseconds(3000));
    }

    private static async Task<Result> RunFile(string root, int port,
        Func<Scope, CancellationToken, Task<Result>> operate,
        Func<Pending, CancellationToken, Task<bool>> reconcile, TimeSpan budget)
    {
        using var deadline = new CancellationTokenSource(budget);
        var cancellation = deadline.Token;
        var key = "loopback-" + port.ToString(CultureInfo.InvariantCulture);
        try
        {
            Directory.CreateDirectory(root);
            var file = Path.Combine(root, key + ".lock");
            FileStream? held = null;
            while (held == null)
            {
                cancellation.ThrowIfCancellationRequested();
                try { held = new FileStream(file, FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.None); }
                catch (IOException) { await Task.Delay(30, cancellation); }
            }
            // The lock file is stable and never unlinked. Replacing it would let two helpers lock
            // different files with the same name. The journal has its own atomic replace path.
            using (held)
            {
                var journal = Path.Combine(root, key + ".pending");
                var scope = new Scope(journal, cancellation);
                Pending? pending;
                try
                {
                    using var source = new FileStream(journal, FileMode.Open, FileAccess.Read, FileShare.Read);
                    if (source.Length is < 2 or > 1024) return Unavailable;
                    pending = await JsonSerializer.DeserializeAsync<Pending>(source, cancellationToken: cancellation);
                    if (!WellFormed(pending)) return Unavailable;
                }
                catch (FileNotFoundException) { pending = null; }
                if (pending != null)
                {
                    if (!await reconcile(pending, cancellation)) return Unavailable;
                    cancellation.ThrowIfCancellationRequested();
                    File.Delete(journal);
                }
                cancellation.ThrowIfCancellationRequested();
                return await operate(scope, cancellation);
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or OperationCanceledException or JsonException or System.Security.SecurityException)
        {
            return Unavailable;
        }
    }

    private static bool WellFormed(Pending? value) => value is { Version: 1 } && value.Operation != Guid.Empty &&
        value.Phase is >= 0 and <= 3 &&
        (value.ExpectedRelay == null || Relay.IsMatch(value.ExpectedRelay) || Item.IsMatch(value.ExpectedRelay)) &&
        (value.Incarnation == null || Incarnation.IsMatch(value.Incarnation));

    internal sealed class Scope
    {
        private readonly string journal;
        private readonly CancellationToken deadline;
        private bool used;

        internal Scope(string journal, CancellationToken deadline)
        {
            this.journal = journal;
            this.deadline = deadline;
        }

        // Exactly one potentially side-effecting call per admission. If execution leaves an
        // ambiguous result, even if it throws, the next operator gets observation only.
        /// <summary>Performs an individually journaled startup and playback
        /// under one admission; startup must be definite and positively revalidated before
        /// the ordinary one-write dispatch. Fail closed before play if the deadline expired.</summary>
        internal async Task<Result> StartupThenPlayback(
            Func<CancellationToken, Func<string, bool>, Task<Result>> startup,
            Func<CancellationToken, Task<string?>> verify,
            string expectedRelay,
            Func<CancellationToken, Task<Result>> play,
            Func<CancellationToken, Task<(string? Key, long? Id)?>>? baseline = null,
            string? entryIncarnation = null)
        {
            if (used || !WellFormed(new Pending(1, Guid.NewGuid(), expectedRelay, null))) return Unavailable;
            used = true;
            // The startup record is KEPT through verify and baseline, then the playback record
            // atomically replaces it: the journal is never absent between the two phases.
            // Phase 3 = startup with a proven pre-existing listener at admission (entry-bound, no
            // launch attempted when written); phase 1 = unbound, or launched-bound after re-journal.
            var started = await DispatchOne(entryIncarnation, null, entryIncarnation == null ? 1 : 3, token => startup(token, RejournalStartup), keepOnSuccess: true);
            if (!started.Definitive || started.Status != 200 || deadline.IsCancellationRequested) return started.Status == 200 ? Unavailable : started;
            var receiver = await verify(deadline);
            if (receiver == null || deadline.IsCancellationRequested) return Unavailable;
            // The baseline is the authenticated observation read from the VERIFIED receiver,
            // after verification and before the playback journal record is created. A failed
            // observation after a possible startup effect is not proof of no effect: refuse
            // non-definitively and keep the startup record for observation.
            var before = baseline == null ? ((string? Key, long? Id)?)null : await baseline(deadline);
            if (baseline != null && before == null)
                return new Result(503, "{\"error\":\"VLC state unavailable\"}", false);
            return await DispatchOne(receiver, expectedRelay, 2, async token =>
            {
                if (token.IsCancellationRequested || await verify(token) != receiver || token.IsCancellationRequested)
                    return new(503, "{\"error\":\"startup receiver changed\"}", true);
                return await play(token);
            }, before?.Key, before?.Id, replaceExisting: true);
        }

        internal async Task<Result> Dispatch(string? incarnation, string? expectedRelay,
            Func<CancellationToken, Task<Result>> send)
        {
            if (used) return Unavailable;
            used = true;
            return await DispatchOne(incarnation, expectedRelay, 2, send);
        }

        // Called by the startup delegate the instant a launch takes effect: rewrites the startup
        // record with the launched process identity (atomic replace under the held lane lock), so
        // recovery can tie settlement to that exact process. A crash before this leaves the
        // original unbound startup record, which recovery treats with the weaker rules.
        // A failure here never reports a definitive refusal: the record stays in its prior
        // state and recovery keeps uncertainty; the delegate stops before file dispatch on false.
        private bool RejournalStartup(string launchedIdentity)
        {
            try
            {
                if (!Incarnation.IsMatch(launchedIdentity)) return false;
                var pending = new Pending(1, Guid.NewGuid(), null, launchedIdentity, 1);
                var temp = journal + ".new";
                try
                {
                    using (var file = new FileStream(temp, FileMode.Create, FileAccess.Write, FileShare.None, 4096, FileOptions.WriteThrough))
                    {
                        JsonSerializer.Serialize(file, pending);
                        file.Flush(flushToDisk: true);
                    }
                    File.Move(temp, journal, overwrite: true);
                }
                finally { try { File.Delete(temp); } catch (IOException) { } catch (UnauthorizedAccessException) { } }
                return true;
            }
            catch (Exception) { /* the record stays as it was; recovery keeps uncertainty */ return false; }
        }

        private async Task<Result> DispatchOne(string? incarnation, string? expectedRelay, int phase, Func<CancellationToken, Task<Result>> send,
            string? previousRelay = null, long? previousId = null, bool keepOnSuccess = false, bool replaceExisting = false)
        {
            var pending = new Pending(1, Guid.NewGuid(), expectedRelay, incarnation, phase, previousRelay, previousId);
            if (!WellFormed(pending)) return Unavailable;
            deadline.ThrowIfCancellationRequested();
            var temp = journal + ".new";
            try
            {
                using (var file = new FileStream(temp, FileMode.Create, FileAccess.Write, FileShare.None, 4096, FileOptions.WriteThrough))
                {
                    JsonSerializer.Serialize(file, pending);
                    file.Flush(flushToDisk: true);
                }
                deadline.ThrowIfCancellationRequested();
                File.Move(temp, journal, overwrite: replaceExisting);
            }
            finally { try { File.Delete(temp); } catch (IOException) { } catch (UnauthorizedAccessException) { } }
            if (deadline.IsCancellationRequested)
            {
                // Deadline before send is independently known non-delivery.
                File.Delete(journal);
                return Unavailable;
            }
            var value = await send(deadline);
            if (value.Definitive && !keepOnSuccess) File.Delete(journal);
            return value;
        }
    }
}
