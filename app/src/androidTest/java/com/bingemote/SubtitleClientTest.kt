package com.bingemote

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class SubtitleClientTest {
    @get:Rule val failureDump = FailureDumpRule()

    @org.junit.Before fun isolateFromForegroundPolling() {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        androidx.test.uiautomator.UiDevice.getInstance(InstrumentationRegistry.getInstrumentation()).pressHome()
        ctx.stopService(android.content.Intent(ctx,MediaControlsService::class.java))
        Thread.sleep(300)
    }
    private suspend fun awaitCondition(timeoutMs:Long=20000, predicate:()->Boolean) {
        val end=System.currentTimeMillis()+timeoutMs
        while(System.currentTimeMillis()<end){if(predicate())return;delay(50)}
        assertTrue("condition not reached within $timeoutMs ms",predicate())
    }

    private class Stub : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        private val server = ServerSocket(0)
        val port = server.localPort
        // The redesign refuses every non-paired plaintext call client-side (RequestGate in
        // HelperClient.secureOpen): subtitle traffic only flows TLS-pinned to the stored pairing.
        // The stub therefore also serves the same fixture over the fixture TLS context so tests
        // can pair to it through the production save path.
        private val tlsServer = AutoSetupCheckTest.HelperTls.context.serverSocketFactory.createServerSocket(0)
        val tlsPort = tlsServer.localPort
        @Volatile var oldPc = false
        @Volatile var errorCode = 0
        @Volatile var unknown = false
        @Volatile var failLoadOnly = false
        @Volatile var emptyMedia = false
        @Volatile var unavailableList = false
        @Volatile var responseBytes = 0
        @Volatile var delayMs = 0L
        @Volatile var running = true
        init { thread(isDaemon = true) { serveLoop(server) }
            thread(isDaemon = true) { serveLoop(tlsServer) } }
        private fun serveLoop(sock_server: ServerSocket) {
            while (running) try {
                sock_server.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    val line = reader.readLine() ?: ""
                    val headers = mutableListOf<String>()
                    while (true) { val h = reader.readLine() ?: break; if (h.isEmpty()) break; headers.add(h) }
                    val len = headers.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
                    val body = CharArray(len); var n = 0
                    while (n < len) { val k = reader.read(body, n, len-n); if (k < 0) break; n += k }
                    requests.add(line + "\n" + headers.joinToString("\n") + "\n" + String(body))
                    val bodyText = String(body, 0, n)
                    val json = if (line.contains("/vlc/relay") && bodyText.contains("playlist.json")) """{"uri":"${HapticTickTest.StatusStub.STUB_ITEM_URI}","itemId":${HapticTickTest.StatusStub.STUB_ITEM_ID},"tapStamp":"${HapticTickTest.StatusStub.STUB_TAP_STAMP}"}""" else if (line.contains("/vlc/relay")) """{"time":30,"length":3600,"volume":128,"state":"playing","currentplid":${HapticTickTest.StatusStub.STUB_ITEM_ID},"information":{"category":{"meta":{"filename":"demo.mkv"}}}}""" else if (failLoadOnly && line.contains("/subtitles/load")) """{"unknown":true,"error":"uncertain"}""" else if (unavailableList && line.contains("/subtitles/list")) """{"mediaId":"opaque-movie","files":[],"unavailable":true}""" else if (emptyMedia && line.contains("/subtitles/list")) """{"mediaId":"","files":[]}""" else if (errorCode > 0) """{"error":"fixture rejection","unknown":$unknown}""" else if (line.contains("/subtitles/list")) """{"mediaId":"opaque-movie","files":[{"id":"opaque-file","name":"Movie.en.srt","trackIds":[]}]}""" else if (line.contains("/subtitles/media")) """{"mediaId":"opaque-movie"}""" else """{"ok":true}"""
                    val code = if (failLoadOnly && line.contains("/subtitles/load")) "503 Fixture" else if (oldPc) "404 Not Found" else if (errorCode > 0) "$errorCode Fixture" else "200 OK"
                    if (delayMs > 0) Thread.sleep(delayMs)
                    val bytes = if (responseBytes > 0) ByteArray(responseBytes) { 32 } else json.toByteArray()
                    sock.getOutputStream().write("HTTP/1.1 $code\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray()+bytes)
                }
            } catch (_: Exception) { }
        }
        override fun close() { running = false; server.close(); tlsServer.close() }
    }
    /** Pair to the stub's TLS role with a GIVEN token through the production SecurePairSave
     *  path (same shape as HapticTickTest.pairWithHelper, token parameterized): the
     *  token-swap lifecycle test needs re-pairs with distinct credentials. */
    private fun pairStubWithToken(store: Store, tlsPort: Int, token: String) {
        val pin = AutoSetupCheckTest.HelperTls.pinHex
        val c = PairedCredential.of(PairedCredential.newPcId(), pin, "127.0.0.1", tlsPort, token)!!
        val outcome = SecurePairSave.save(store.securePairStore, c.host, c.port, "FakePC", "fixture",
            SecureHttp.BoundPin(pin, token), c.pcId)
        org.junit.Assert.assertEquals(SecurePairSave.Outcome.SAVED, outcome)
    }
    @Test fun listIsReadOnlyAndLoadSendsOpaqueIdsWithPairingToken() {
        Stub().use { stub ->
            // The redesign sends subtitle traffic only TLS-pinned to the stored pairing
            // (RequestGate): pair for real, then the wire shows the pairing's own token.
            val ctx=InstrumentationRegistry.getInstrumentation().targetContext
            val store=Store(ctx); HapticTickTest.pairWithHelper(store, stub.tlsPort, "fixture")
            val pairToken=(store.helperPairing() as? PairedCredential.State.Secure)!!.credential.token
            val listing = HelperClient.subtitleFiles("127.0.0.1", stub.tlsPort, pairToken)
            assertEquals("Movie.en.srt", listing.files.single().name)
            assertEquals(1, stub.requests.size)
            assertTrue(stub.requests.single().startsWith("GET /subtitles/list"))
            assertTrue(stub.requests.single().contains("X-BingeMote-Token: $pairToken", true))
            assertTrue(HelperClient.loadSubtitle("127.0.0.1",stub.tlsPort,pairToken,listing.mediaId,listing.files.single().id))
            val request = stub.requests.last()
            assertTrue(request.startsWith("POST /subtitles/load"))
            assertTrue(request.contains("opaque-movie")); assertTrue(request.contains("opaque-file"))
            assertFalse(request.contains("Movie.en.srt"))
        }
    }
    @Test fun oldPcFailureHidesFolderQuietlyAndKeepsExistingLoadedTracks() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        Stub().use { stub ->
            stub.oldPc = true
            HapticTickTest.seedPrefs(ctx,false,stub.port)
            val store = Store(ctx); HapticTickTest.pairWithHelper(store, stub.tlsPort, "fixture")
            val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main)
            try {
                val remote = RemoteState(ctx,store,scope)
                withContext(Dispatchers.Main) { remote.debugSeedStatus();remote.refreshSubtitleFiles() }
                // The request must actually have happened before we assert the quiet outcome.
                repeat(100) { if (stub.requests.isNotEmpty()) return@repeat; delay(30) }
                assertTrue("subtitle list was never requested", stub.requests.isNotEmpty())
                awaitCondition(8000) { !remote.subtitleFilesLoading }
                // Owner's rule: an older PC app hides folder subtitles silently -
                // no error line, no Retry. This is the CONNECTED older-PC case: the
                // VLC link is fine, so its status and embedded tracks stay; only the
                // folder section hides. (Fully disconnected is a UI concern covered
                // by SubtitleSheetTest: the sheet then shows only Off, no stale tracks.)
                assertNull(remote.subtitleFileError)
                assertNull(remote.subtitleFolder)
                assertNotNull("loaded status must survive old PC",remote.status)
            } finally { scope.cancel() }
        }
    }
    @Test fun unavailableMessageClearsOnNextQuietFailure() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        Stub().use { stub ->
            stub.unavailableList = true
            HapticTickTest.seedPrefs(ctx,false,stub.port)
            val store = Store(ctx); HapticTickTest.pairWithHelper(store, stub.tlsPort, "fixture")
            val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main)
            try {
                val remote = RemoteState(ctx,store,scope)
                withContext(Dispatchers.Main) { remote.debugSeedStatus();remote.refreshSubtitleFiles() }
                repeat(100) { if (stub.requests.isNotEmpty()) return@repeat; delay(30) }
                assertTrue("subtitle list was never requested", stub.requests.isNotEmpty())
                awaitCondition(8000) { !remote.subtitleFilesLoading }
                // The helper's own unavailable answer sets the message (sheet shows it + Retry).
                assertEquals("Can't check subtitle files right now.", remote.subtitleFileError)
                // A later quiet check that fails quietly (older PC 404) must clear the leftover.
                stub.oldPc = true; stub.unavailableList = false
                val listCallsBefore = stub.requests.count { it.startsWith("GET /subtitles/list") }
                withContext(Dispatchers.Main) { remote.refreshSubtitleFiles(quiet = true) }
                // A quiet refresh never raises the loading flag - that is its point (no
                // spinner). Wait for the request to actually reach the stub, then for the
                // state write to land, instead of watching a spinner that never shows.
                awaitCondition(8000) { stub.requests.count { it.startsWith("GET /subtitles/list") } > listCallsBefore }
                awaitCondition(8000) { remote.subtitleFileError == null }
                assertNull(remote.subtitleFileError)
                assertNull(remote.subtitleFolder)
            } finally { scope.cancel() }
        }
    }
    @Test fun answeringPcFailureShowsListErrorAndClearsFolder() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        Stub().use { stub ->
            stub.errorCode = 503
            HapticTickTest.seedPrefs(ctx,false,stub.port)
            val store = Store(ctx); HapticTickTest.pairWithHelper(store, stub.tlsPort, "fixture")
            val scope = CoroutineScope(SupervisorJob()+Dispatchers.Main)
            try {
                val remote = RemoteState(ctx,store,scope)
                withContext(Dispatchers.Main) { remote.debugSeedStatus();remote.refreshSubtitleFiles() }
                repeat(100) { if (stub.requests.isNotEmpty()) return@repeat; delay(30) }
                assertTrue("subtitle list was never requested", stub.requests.isNotEmpty())
                awaitCondition(8000) { !remote.subtitleFilesLoading }
                // Expected behavior: an ANSWERING helper whose subtitle
                // check fails keeps an honest message (the sheet renders it with
                // Retry); only gone/older/unpaired PCs stay quiet.
                assertEquals("Can't check subtitle files right now.", remote.subtitleFileError)
                assertNull(remote.subtitleFolder)
            } finally { scope.cancel() }
        }
    }
    @Test fun selectFallsBackOnlyForExplicit404() {
        Stub().use { stub ->
            stub.oldPc = true
            val ctx=InstrumentationRegistry.getInstrumentation().targetContext
            val store=Store(ctx); HapticTickTest.pairWithHelper(store, stub.tlsPort, "fixture")
            val pairToken=(store.helperPairing() as? PairedCredential.State.Secure)!!.credential.token
            assertFalse(HelperClient.selectSubtitle("127.0.0.1",stub.tlsPort,pairToken,-1))
            stub.oldPc = false
            assertTrue(HelperClient.selectSubtitle("127.0.0.1",stub.tlsPort,pairToken,-1))
        }
    }
    @Test fun oversizedSubtitleResponseIsRejected() {
        Stub().use { stub ->
            stub.responseBytes = 524289
            val ctx=InstrumentationRegistry.getInstrumentation().targetContext
            val store=Store(ctx); HapticTickTest.pairWithHelper(store, stub.tlsPort, "fixture")
            val pairToken=(store.helperPairing() as? PairedCredential.State.Secure)!!.credential.token
            try { HelperClient.subtitleFiles("127.0.0.1",stub.tlsPort,pairToken); fail("oversize accepted") }
            catch (_: HelperClient.Unreachable) { }
        }
    }

    @Test fun delayedSelectAndErrorNeverMasqueradeAs404Fallback() {
        Stub().use { stub ->
            stub.delayMs = 2300
            val ctx=InstrumentationRegistry.getInstrumentation().targetContext
            val store=Store(ctx); HapticTickTest.pairWithHelper(store, stub.tlsPort, "fixture")
            val pairToken=(store.helperPairing() as? PairedCredential.State.Secure)!!.credential.token
            val start=System.nanoTime()
            assertTrue(HelperClient.selectSubtitle("127.0.0.1",stub.tlsPort,pairToken,-1))
            assertTrue((System.nanoTime()-start)/1_000_000 >= 2000)
        }
        ServerSocket(0).use { absent ->
            val port=absent.localPort;absent.close()
            try { HelperClient.selectSubtitle("127.0.0.1",port,"fixture",-1);fail("unreachable accepted") }
            catch (_: Exception) { }
        }
    }

    @Test fun quietRefreshCoalescesSlowListingInsteadOfStarvingIt() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        Stub().use { stub ->
            stub.delayMs=3000
            HapticTickTest.seedPrefs(ctx,false,stub.port)
            val store=Store(ctx); HapticTickTest.pairWithHelper(store, stub.tlsPort, "fixture")
            val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
            try {
                val remote=RemoteState(ctx,store,scope)
                withContext(Dispatchers.Main){remote.refreshSubtitleFiles()}
                // Wall-clock delay(2000) here raced the emulator main dispatcher: when
                // the first listing had not reached the stub yet, the quiet refresh
                // started a second request (run 45355708507). Wait for the request to
                // actually arrive; the 3s server delay keeps it in flight, so the
                // quiet refresh must coalesce deterministically.
                awaitCondition(8000){stub.requests.isNotEmpty()}
                withContext(Dispatchers.Main){remote.refreshSubtitleFiles(quiet=true)}
                awaitCondition(8000){remote.subtitleFolder!=null || remote.subtitleFileError!=null}
                assertEquals("listing error=${remote.subtitleFileError}; requests=${stub.requests}","opaque-movie",remote.subtitleFolder?.mediaId)
                assertEquals(1,stub.requests.size)
                assertFalse(remote.subtitleFilesLoading)
            } finally {scope.cancel()}
        }
    }

    @Test fun pendingSubtitleChoicesCoalesceToLatestOff() = runBlocking {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        java.io.File(ctx.filesDir,"subtitle-operations.json").delete()
        Stub().use { stub ->
            HapticTickTest.seedPrefs(ctx,false,stub.port)
            val store=Store(ctx); HapticTickTest.pairWithHelper(store, stub.tlsPort, "fixture")
            val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
            try {
                val remote=RemoteState(ctx,store,scope)
                // Establish the verified item and its tap stamp before the first listing;
                // the first real identity can clear a listing fetched before it.
                withContext(Dispatchers.Main){remote.pollOnce()}
                withContext(Dispatchers.Main){remote.refreshSubtitleFiles()}
                awaitCondition(){remote.subtitleFolder!=null}
                stub.delayMs=2800
                withContext(Dispatchers.Main){remote.pickSubtitle(1)}
                awaitCondition(){stub.requests.any{it.startsWith("POST /subtitles/select")}}
                withContext(Dispatchers.Main){remote.pickSubtitle(2);remote.pickSubtitle(3);remote.pickSubtitle(-1)}
                awaitCondition(){!remote.subtitleFilesLoading && remote.pickedSubtitle == -1}
                val selects=stub.requests.filter{it.startsWith("POST /subtitles/select")}
                assertEquals(2,selects.size)
                assertTrue(selects.last().contains("\"trackId\":-1"))
                assertEquals(-1,remote.pickedSubtitle)
                assertFalse(remote.subtitleFilesLoading)
            } finally {scope.cancel()}
        }
    }

    @Test fun typedSubtitleRejectionDistinguishesPostMutationUnknown() {
        Stub().use {stub->
            stub.errorCode=409
            val ctx=InstrumentationRegistry.getInstrumentation().targetContext
            val store=Store(ctx); HapticTickTest.pairWithHelper(store, stub.tlsPort, "fixture")
            val pairToken=(store.helperPairing() as? PairedCredential.State.Secure)!!.credential.token
            try{HelperClient.loadSubtitle("127.0.0.1",stub.tlsPort,pairToken,"movie","file");fail("rejection accepted")}
            catch (_:HelperClient.SubtitleRejected){}
            stub.unknown=true
            try{HelperClient.loadSubtitle("127.0.0.1",stub.tlsPort,pairToken,"movie","file");fail("unknown accepted")}
            catch (_:HelperClient.Unreachable){}
        }
    }

    @Test fun supersededLoadUnknownSurvivesLaterOffAndEmptyList() = runBlocking {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        java.io.File(ctx.filesDir,"subtitle-operations.json").delete()
        Stub().use {stub->
            HapticTickTest.seedPrefs(ctx,false,stub.port)
            val store=Store(ctx); HapticTickTest.pairWithHelper(store, stub.tlsPort, "fixture")
            val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
            try {
                val remote=RemoteState(ctx,store,scope)
                // Verified status (with the item's tap stamp) must be in before the folder
                // refresh and any mutation: the redesign wipes a just-landed folder when a poll
                // first establishes the media identity ("a new video clears the remembered
                // subtitle pick", RemoteState.kt:330-341), so refresh after the poll.
                withContext(Dispatchers.Main){remote.pollOnce()}
                withContext(Dispatchers.Main){remote.refreshSubtitleFiles()}
                awaitCondition(){remote.subtitleFolder!=null}
                stub.delayMs=700;stub.failLoadOnly=true
                withContext(Dispatchers.Main){remote.loadSubtitleFile(remote.subtitleFolder!!.files.single())}
                delay(200)
                withContext(Dispatchers.Main){remote.pickSubtitle(-1)}
                delay(3000)
                assertTrue(remote.subtitleOutcomeUnknown)
                assertNotNull(remote.subtitleFileError)
                assertNotEquals(-1,remote.pickedSubtitle)
                stub.delayMs=0;stub.emptyMedia=true
                withContext(Dispatchers.Main){remote.refreshSubtitleFiles()};delay(300)
                assertTrue("stopped/empty identity must not clear uncertainty",remote.subtitleOutcomeUnknown)
                stub.emptyMedia=false
                withContext(Dispatchers.Main){remote.refreshSubtitleFiles()};delay(300)
                assertTrue("same media resume must not clear uncertainty",remote.subtitleOutcomeUnknown)
                store.host="127.0.0.2" // same paired token, rediscovered address
                val recreated=withContext(Dispatchers.Main){RemoteState(ctx,store,scope)}
                delay(300)
                assertTrue("recreation must preserve uncertainty",recreated.subtitleOutcomeUnknown)
                assertNotNull(recreated.subtitleFileError)
            } finally {scope.cancel()}
        }
    }

    @Test fun preDispatchMarkerSurvivesRecreationDuringSlowMutation() = runBlocking {
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        java.io.File(ctx.filesDir,"subtitle-operations.json").delete()
        Stub().use{stub->
            HapticTickTest.seedPrefs(ctx,false,stub.port)
            val store=Store(ctx)
            val lifecycleToken="a1".repeat(32); val repairedToken="b2".repeat(32)
            pairStubWithToken(store, stub.tlsPort, lifecycleToken)
            val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
            try{
                val remote=RemoteState(ctx,store,scope)
                // Poll first (verified status + media identity), then refresh - a refresh
                // before the first poll loses the listing to the poll (RemoteState.kt:330-341).
                withContext(Dispatchers.Main){remote.pollOnce()}
                withContext(Dispatchers.Main){remote.refreshSubtitleFiles()}
                awaitCondition(){remote.subtitleFolder!=null}
                stub.delayMs=2500
                withContext(Dispatchers.Main){remote.loadSubtitleFile(remote.subtitleFolder!!.files.single())}
                delay(300)
                val recreated=withContext(Dispatchers.Main){RemoteState(ctx,store,scope)}
                delay(300)
                assertTrue("in-flight marker must exist before response",recreated.subtitleOutcomeUnknown)
                pairStubWithToken(store, stub.tlsPort, repairedToken)
                val repaired=withContext(Dispatchers.Main){RemoteState(ctx,store,scope)}
                delay(300)
                assertFalse("different pair token must not inherit warning",repaired.subtitleOutcomeUnknown)
                delay(3000)
                pairStubWithToken(store, stub.tlsPort, lifecycleToken)
                withContext(Dispatchers.Main){recreated.refreshSubtitleFiles(quiet=true)}
                delay(300)
                assertFalse("completed request reconciles reconstructed state",recreated.subtitleOutcomeUnknown)
            }finally{scope.cancel()}
        }
    }

}
