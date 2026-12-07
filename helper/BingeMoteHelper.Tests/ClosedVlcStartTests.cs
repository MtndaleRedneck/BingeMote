using BingeMoteHelper;
using System.Diagnostics;
using System.Net;
using Xunit;

namespace BingeMoteHelper.Tests;

[Collection("ProgramState")]
public class ClosedVlcStartTests
{
    [Fact] public async Task RealVlcClosedIsStartedForAPhoneStream() {
        const int port = 8097; const string pw = "fixture";
        foreach (var p in Process.GetProcessesByName("vlc")) { try { p.Kill(true); p.WaitForExit(5000); } catch { } }
        var sw = Stopwatch.StartNew();
        var err = await Movies.EnsureVlcRunning(port, pw, IPAddress.Loopback);
        Console.WriteLine("EnsureVlcRunning returned " + (err ?? "null (VLC answering)") + " after " + sw.ElapsedMilliseconds + " ms");
        try {
            Assert.Null(err);
            var again = await VlcRelay.Forward(port, pw, new VlcRelay.Checked("status.json", ""));
            Assert.Equal(200, again.status);
        } finally {
            foreach (var p in Process.GetProcessesByName("vlc")) { try { p.Kill(true); } catch { } }
        }
    }
}
