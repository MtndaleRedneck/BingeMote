using System.Diagnostics;
using System.Globalization;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace PlaybackCoordination;

// Shared on-disk protocol between the two Windows helper products. Changing the directory,
// key or record format in only one product would silently break coordination.
internal static class PlaybackLane
{
    internal sealed record Result(int Status, string Body, bool Definitive);
    internal sealed record Pending(int Version, Guid Operation, string? ExpectedRelay, string? Incarnation);
    private static readonly Regex Relay = new(@"^http://127\.0\.0\.1:[0-9]{1,5}/m/[0-9a-f]{32}$", RegexOptions.CultureInvariant);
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
        (value.ExpectedRelay == null || Relay.IsMatch(value.ExpectedRelay)) &&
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
        internal async Task<Result> Dispatch(string? incarnation, string? expectedRelay,
            Func<CancellationToken, Task<Result>> send)
        {
            if (used) return Unavailable;
            used = true;
            var pending = new Pending(1, Guid.NewGuid(), expectedRelay, incarnation);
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
                File.Move(temp, journal, overwrite: false);
            }
            finally { try { File.Delete(temp); } catch (IOException) { } catch (UnauthorizedAccessException) { } }
            if (deadline.IsCancellationRequested)
            {
                // Deadline before send is independently known non-delivery.
                File.Delete(journal);
                return Unavailable;
            }
            var value = await send(deadline);
            if (value.Definitive) File.Delete(journal);
            return value;
        }
    }
}
