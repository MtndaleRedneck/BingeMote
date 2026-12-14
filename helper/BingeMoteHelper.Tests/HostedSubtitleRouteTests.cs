using BingeMoteHelper;
using Xunit;

namespace BingeMoteHelper.Tests;

[Collection("ProgramState")]
public class HostedSubtitleRouteTests : IDisposable
{
    private readonly string root = Path.Combine(Path.GetTempPath(), "subtitle-hosted-" + Guid.NewGuid().ToString("N"));
    public HostedSubtitleRouteTests() => Directory.CreateDirectory(root);
    public void Dispose() { try { Directory.Delete(root, true); } catch { } }

    // Hosted-only over the REAL HTTPS listener: the aligned product is fail-closed HTTPS-only
    // (HttpServer.Start throws without a complete TLS identity), so this token/method gate can
    // no longer run over plaintext. Same hosted-fresh guard, isolated test port and
    // isolated TLS identity as the WinRuntime TLS leg. The client pins that verified
    // test identity. Cleanup removes the test's own cert, marker and journal ONLY
    // once the 8489 bindings are proven gone (they are this test's own creations - the guard
    // proved a fresh machine - and the WinRuntime leg's freshness guard later in the same
    // job must still see a clean machine).
    [Fact] public async Task SubtitleRoutesRequireTokenAndCorrectMethod() {
        WinRuntimeTlsTests.AssertHostedFreshRunner();
        const int testPort = 8489;
        var cfgDir = Path.Combine(root, "cfg");
        Directory.CreateDirectory(cfgDir);
        Program.RedirectDataDirForTests(cfgDir);
        HttpServer.PortOverrideForTests = testPort;
        try {
            Assert.Equal(0, TlsSetup.Run(testPort, explicitSetup: true));
            Assert.True(HelperTls.RuntimeReady(testPort, out var tlsWhy), tlsWhy);
            using var server = new HttpServer(); server.Start();
            var (markerState, marker) = TlsMarkerStore.Read();
            Assert.Equal(MarkerState.Present, markerState);
            Assert.NotNull(marker);
            var testThumbprint = marker!.Thumbprint;
            using var handler = new HttpClientHandler {
                ServerCertificateCustomValidationCallback = (_, cert, _, _) => cert != null &&
                    string.Equals(cert.Thumbprint, testThumbprint, StringComparison.OrdinalIgnoreCase)
            };
            using var client = new HttpClient(handler);
            string baseUrl = $"https://127.0.0.1:{testPort}/subtitles/";
            await SubtitleRouteContract.AssertRequiresToken(client, baseUrl);
            const string token = "unit-subtitle-token";
            lock (Program.PhonesLock) Program.Phones.Add(new Program.PairedPhone { Token = token, Name = "test" });
            try {
                await SubtitleRouteContract.AssertMethods(client, baseUrl, "X-BingeMote-Token", token);
            } finally { lock (Program.PhonesLock) Program.Phones.RemoveAll(p => p.Token == token); }
        } finally {
            HttpServer.PortOverrideForTests = 0;
            Program.ResetDataDirForTests();
            bool bindingsGone = WinRuntimeTlsTests.TryDeleteProvenTestBindings();
            // Cert + marker + journal are removed only once the 8489 bindings are proven gone.
            // Inside the helper the cert is verified deleted BEFORE the marker goes, so a
            // retained cert always keeps its provenance; any failure keeps all evidence and
            // the WinRuntime leg's freshness guard then fails loudly on the residue.
            if (bindingsGone) WinRuntimeTlsTests.TryDeleteProvenIdentityAndMarkers();
        }
    }

}
