package com.bingemote

import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

/** A helper found on the network by UDP broadcast. */
data class DiscoveredHelper(val host: String, val port: Int, val name: String)

/**
 * Client for this product's Windows helper: mouse, scroll, zoom and keyboard over LAN HTTPS.
 * Product identity, ports and wire header are supplied by the product-specific adapter.
 * Every request carries the pairing token and goes over HTTPS pinned to the PC's key,
 * which the phone remembers the first time it pairs. Pairing trades a one-time 4-digit code
 * (shown on the PC) for the token. A different key later is refused and needs a new pairing.
 */
object HelperClient {
    const val DEFAULT_PORT = HelperWire.DEFAULT_PORT
    const val DISCOVERY_PORT = HelperWire.DISCOVERY_PORT
    private const val DISCOVER_MAGIC = "BINGEMOTE_DISCOVER_V1"
    internal const val REPLY_MAGIC = HelperWire.REPLY_MAGIC

    open class Unreachable(val msg: String) : Exception(msg)
    class SubtitleRejected(val detail: String, val status: Int? = null, val partial: Boolean = false) : Exception(detail)
    class MissingRoute : Unreachable(HelperWire.MISSING_ROUTE)
    /** The PC answered but could not verify VLC settings right now: retry, never re-pair. */
    class PcSetupUnknown(msg: String) : Exception(msg)
    /** Shown to the user. The raw socket text ("failed to connect to /192.168.1.5 (port 8488) after 2500ms") used to leak into Movies. */
    private const val NO_PC = HelperWire.NO_PC
    class BadToken(val msg: String) : Exception(msg)
    class BadPairCode(val msg: String) : Exception(msg)
    /** The PC could not be connected to at all (off, sleeping, new address). */
    class ConnectTimeout(val msg: String) : Exception(msg)


    /** The PC changed its key since pairing. Never retried, never downgraded: the phone must be paired again from the PC. */
    class KeyChanged(val localGate: Boolean = false) : Unreachable("This PC's security key changed, so the phone refused to connect. If you did not reinstall or reset ${HelperWire.PRODUCT} on the PC, do not continue. To pair again, open Pair on the PC and pair this phone from the start.")
    /** No usable secure pairing (unpaired, old plain pairing, interrupted save, unreadable store). Nothing is sent. */
    class NotPairedSecurely : Unreachable("This phone needs to be paired again. Open Pair on the PC and pair this phone.")
    /** The stored pairing is an old plain-HTTP one this app version refuses to use: name the real fix. */
    class NeedsPcUpdate : Unreachable("The PC app is too old for this phone app. Update ${HelperWire.PRODUCT} on the PC, then open Pair on the PC and pair this phone.")

    /** Supplies the loaded secure record (the app sets it from Store.helperPairing()). Null source means nothing can be sent. */
    @Volatile internal var pairingSource: () -> PairedCredential? = { null }
    /** True while the stored pairing is a legacy plain-HTTP one (NeedsRepair): refusals then carry the update message. */
    @Volatile internal var pairingNeedsRepair: () -> Boolean = { false }

    /** Heal probes are throttled per PC: while a latch is set the poll loop must not probe on every pass. */
    private val lastHealProbeAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun credential(): PairedCredential = pairingSource() ?: throw if (pairingNeedsRepair()) NeedsPcUpdate() else NotPairedSecurely()

    /** Only https to the stored PC address, pinned to the stored key; the address and token args must still match that record (the token is the pairing the call was made for); nothing is sent otherwise. */
    private fun secureOpen(host: String, port: Int, path: String, expectedToken: String, connectMs: Int = 4000, readMs: Int = 5000, expectedRecord: PairedCredential? = null): HttpURLConnection {
        val c = when (val d = RequestGate.decide(pairingSource, host, port, expectedToken)) {
            is RequestGate.Decision.Allow -> d.credential
            RequestGate.Decision.NotPaired -> throw if (pairingNeedsRepair()) NeedsPcUpdate() else NotPairedSecurely()
            RequestGate.Decision.KeyChanged -> throw KeyChanged(localGate = true)   // after a key change nothing more is sent until re-pair
        }
        if (expectedRecord != null && c.encode() != expectedRecord.encode()) throw NotPairedSecurely()
        val conn = SecureHttp.open(c.policy(), c.pcId, c.host, c.port, path, false, null, connectMs, readMs).connection
        // Same snapshot `c` supplies address, pin and token: a re-pair between two reads can never mix them.
        conn.setRequestProperty(HelperWire.TOKEN_HEADER, c.token)
        return conn
    }

    internal fun isKeyMismatch(e: Throwable?): Boolean {
        var x = e; var n = 0
        while (x != null && n++ < 8) { if (x is PinMismatchException) return true; x = x.cause }
        return false
    }
    private fun mapFailure(e: Exception): Exception = if (e is KeyChanged) e else if (isKeyMismatch(e)) KeyChanged() else Unreachable(NO_PC)

    /** The mouse screen's live connection: while it is open, move/scroll/zoom/button go
     * out as fire-and-forget frames on it and the HTTP request below never happens. */
    @Volatile var live: LiveWs? = null

    /** One shared worker for fire-and-forget calls (button release on background/leave) -
     * replaces ad-hoc `Thread {}` spawns that piled up one executor per gesture. */
    val io: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, HelperWire.IO_THREAD).apply { isDaemon = true }
    }

    private fun post(host: String, port: Int, path: String, body: JSONObject, token: String, timeoutMs: Int = 5000, expectedRecord: PairedCredential? = null) {
        val c = secureOpen(host, port, path, token, timeoutMs, timeoutMs, expectedRecord)
        try {
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            val bytes = body.toString().toByteArray(Charsets.UTF_8)
            c.outputStream.use { os: OutputStream -> os.write(bytes) }
            when (c.responseCode) {
                in 200..299 -> return
                else -> throw failure(c)
            }
        } catch (e: BadToken) { throw e }
        catch (e: Unreachable) { throw e }
        catch (e: ConnectTimeout) { throw e }
        catch (e: java.net.SocketTimeoutException) { throw ConnectTimeout(NO_PC) }
        catch (e: java.net.ConnectException) { throw ConnectTimeout(NO_PC) }
        catch (e: java.net.UnknownHostException) { throw ConnectTimeout(NO_PC) }
        catch (e: Exception) { throw mapFailure(e) }
        finally { releaseQuietly(c) }
    }

    /** True when the helper answers and accepts the token. */
    fun ping(host: String, port: Int, token: String): Boolean = try {
        // 1.5 s: a liveness probe must answer fast or be counted dead.
        post(host, port, "/ping", JSONObject(), token, 1500); true
    } catch (e: Exception) { false }

    /** A Your PC liveness check must not borrow a different pairing at the same address. */
    internal fun pingHeld(record: PairedCredential) {
        post(record.host, record.port, "/ping", JSONObject(), record.token, 1500, record)
    }

    private fun get(host: String, port: Int, path: String, token: String, timeoutMs: Int = 5000, expectedRecord: PairedCredential? = null): JSONObject {
        val c = secureOpen(host, port, path, token, timeoutMs, timeoutMs, expectedRecord)
        try {
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            when (c.responseCode) {
                in 200..299 -> return JSONObject(c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
                503 -> if (path == "/vlc/setup-status") throw PcSetupUnknown("The PC could not verify VLC settings.") else throw failure(c)
                else -> throw failure(c)
            }
        } catch (e: BadToken) { throw e }
        catch (e: PcSetupUnknown) { throw e }
        catch (e: Unreachable) { throw e }
        catch (e: ConnectTimeout) { throw e }
        catch (e: java.net.SocketTimeoutException) { throw ConnectTimeout(NO_PC) }
        catch (e: java.net.ConnectException) { throw ConnectTimeout(NO_PC) }
        catch (e: java.net.UnknownHostException) { throw ConnectTimeout(NO_PC) }
        catch (e: Exception) { throw mapFailure(e) }
        finally { releaseQuietly(c) }
    }

    /**
     * Turn an error response into the right exception. The helper answers its known
     * routes with a JSON body carrying a readable "detail" - show THAT, never a guess.
     * Only a bare 404 (no helper JSON) means the route is missing: the PC is too old.
     */
    private fun failure(c: HttpURLConnection, alreadyRead: String? = null): Exception {
        val code = c.responseCode
        // Read the error body ONCE (a second read always comes back empty, which used to
        // swallow the detail on 401/403). Callers that already consumed it (postForBody)
        // hand the text in - re-reading the stream would lose every detail (round-7 S7-1).
        val text = alreadyRead ?: try {
            c.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
        } catch (e: Exception) { "" }
        val json = try { JSONObject(text) } catch (e: Exception) { null }
        // The helper's IP guard also answers 403 ("not a private address") - that is a
        // network path problem, not a revoked pairing (I5). Only a token 401/403 with a
        // "bad token" body means pair again.
        if (code == 401 || code == 403) {
            val err = json?.optString("error")
            if (code == 401 || err == "bad token") return BadToken("The PC rejected the pairing token.")
        }
        val detail = json?.optString("detail")?.takeIf { it.isNotBlank() }
        if (detail != null) return Unreachable(detail)
        if (code == 404) return MissingRoute()
        return Unreachable("The PC answered with an error ($code).")
    }

    /** Lifts a key-change latch when the stored address answers a handshake-only probe with the stored key again.
     *  Sends no application bytes. A PC whose key really changed never matches, so it stays latched until re-pair.
     *  Limit: the probe cannot tell a real PC from something relaying raw TCP to it. An in-path relay could pass this one probe and lift the alarm; every
     *  real connection is still pinned and fails closed, so no data moves, and a later mismatch latches again. */
    fun healKeyChange(expectedPcId: String): Boolean {
        val c = pairingSource() ?: return false
        if (c.pcId != expectedPcId) return false   // the pairing changed under the caller: never touch another PC's latch
        if (!KeyChangeState.isChanged(c.pcId)) return false
        val now = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
        var allowed = false
        lastHealProbeAt.compute(c.pcId) { _, last -> if (last != null && now - last < 60_000L) last else { allowed = true; now } }
        if (!allowed) return false
        val genBefore = KeyChangeState.generation(c.pcId)   // a mismatch recorded after this point must survive the probe
        if (SecureHttp.probe(c.policy(), c.pcId, c.host, c.port, 1500) != SecureHttp.ProbeResult.MATCH) return false
        if (pairingSource()?.encode() != c.encode()) return false   // re-check the complete held identity before clearing
        return KeyChangeState.clearIfUnchanged(c.pcId, genBefore)
    }

    private const val OLD_PC_STREAM = "The PC could not start the stream. Open VLC on the PC first, or update ${HelperWire.PRODUCT} on the PC (older versions cannot open VLC for you)."

    /** One answer from the PC's VLC relay: VLC's JSON text, or a typed failure. The VLC password never leaves the PC. */
    /** At most 64 KB of an error body (the success path caps at 2 MB). */
    private fun readCapped(ins: java.io.InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(4096)
        while (out.size() < 65536) { val n = ins.read(buf); if (n < 0) break; out.write(buf, 0, n) }
        return out.toByteArray()
    }

    private fun relayCall(path: String, body: JSONObject, connectMs: Int, readMs: Int): String {
        val c = credential()
        return relayCallBound(c.host, c.port, c.token, path, body, connectMs, readMs)
    }

    private fun relayCallBound(host: String, port: Int, token: String, path: String, body: JSONObject, connectMs: Int, readMs: Int, expectedRecord: PairedCredential? = null, responseIdentity: ((String?) -> Unit)? = null, beforeSend: () -> Unit = {}): String {
        val conn = secureOpen(host, port, path, token, connectMs, readMs, expectedRecord)
        try {
            conn.connectTimeout = connectMs
            conn.readTimeout = readMs
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            beforeSend()
            conn.outputStream.use { os: OutputStream -> os.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code == 200) {
                val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192)
                conn.inputStream.use { ins ->
                    var n = ins.read(buf); var total = 0
                    while (n >= 0) { total += n; if (total > 2 * 1024 * 1024) throw java.io.IOException("too large"); out.write(buf, 0, n); n = ins.read(buf) }
                }
                responseIdentity?.invoke(HostedPlaybackIds.vlc(conn.getHeaderField("X-Hosted-Playback-Id")))
                return out.toByteArray().toString(Charsets.UTF_8)
            }
            // Only 401 is a dead pairing token: the helper always answers token rejections 401.
            // A 403 here is the helper's IP guard ("not a private address") - a network path
            // problem (I5), never a re-pair, so it falls through to the generic error below.
            if (code == 401) throw BadToken("The PC rejected the pairing token.")
            if (code == 404) throw MissingRoute()
            // 422: VLC rejected the PC's password (never a dead pairing token - that is 401).
            // Surfaced as Vlc.BadAuth so the one allowed adopt-heal runs, exactly as a direct
            // VLC 401 did before VLC control moved behind the relay.
            if (code == 422) throw Vlc.BadAuth("VLC rejected the password.")
            if (path == "/vlc/play-stream") {
                // A PC that has the closed-VLC start answers 500 with a plain reason. A PC without it
                // answers 502 when VLC is closed. Say which, instead of a generic failure.
                if (code == 502) throw Vlc.PcStreamError(OLD_PC_STREAM, code)
                if (code == 503) {
                    // A current PC with a damaged pairing store also answers 503 ("store broken"):
                    // that is not an old PC, so it falls through to the generic handling below.
                    val body503 = try { conn.errorStream?.use { readCapped(it).toString(Charsets.UTF_8) } ?: "" } catch (_: Exception) { "" }
                    if (!body503.contains("store broken")) throw Vlc.PcStreamError(OLD_PC_STREAM, code)
                }
                if (code == 500 || code == 504) {
                    val detail = try { JSONObject(conn.errorStream?.use { readCapped(it).toString(Charsets.UTF_8) } ?: "").optString("detail", "") } catch (_: Exception) { "" }
                    if (detail.isNotBlank()) throw Vlc.PcStreamError(detail, code)
                }
            }
            if (code == 504) throw Vlc.ConnectTimeout("VLC did not answer in time.")
            if (code == 502 || code == 503) throw Vlc.Unreachable("Could not reach VLC.")
            throw Vlc.VlcError("The PC answered with error $code.", code)
        } catch (e: BadToken) { throw e }
        catch (e: Vlc.BadAuth) { throw e }
        catch (e: Unreachable) { throw e }
        catch (e: Vlc.Unreachable) { throw e }
        catch (e: Vlc.ConnectTimeout) { throw e }
        catch (e: Vlc.VlcError) { throw e }
        catch (e: java.net.SocketTimeoutException) { throw Unreachable(NO_PC) }
        catch (e: java.net.ConnectException) { throw Unreachable(NO_PC) }
        catch (e: java.net.UnknownHostException) { throw Unreachable(NO_PC) }
        catch (e: Exception) { throw mapFailure(e) }
        finally { releaseQuietly(conn) }
    }

    /** A VLC web-interface request ([page] is status.json or browse.json) sent through the PC over pinned TLS. */
    /** Plain status reads also accept whatever else is playing on the PC (media=any). Older PC
     *  helpers ignore the field. Serving decisions use [vlcStatusHeld], which never asks for it, and
     *  while this phone is streaming (or checking what follows a stream) every read is VLC only. */
    private fun relayBody(page: String, query: String): JSONObject {
        val body = JSONObject().put("page", page).put("query", query)
        if (query.isEmpty() && (page == "status.json" || page == "playlist.json") && !phoneStreamInPlay()) body.put("media", "any")
        return body
    }

    private fun phoneStreamInPlay(): Boolean = runCatching {
        MediaControlsStream.active || MediaControlsStream.generation() != null || MediaControlsService.awaitingPostStream()
    }.getOrDefault(false)

    fun vlcRelay(page: String, query: String, connectMs: Int, readMs: Int): String =
        relayCall("/vlc/relay", relayBody(page, query), connectMs, readMs)

    /** A multi-step action keeps using the endpoint it captured; an outdated pair fails closed. */
    internal fun vlcRelayBound(host: String, port: Int, token: String, page: String, query: String, connectMs: Int = 4000, readMs: Int = 4000): String =
        relayCallBound(host, port, token, "/vlc/relay", relayBody(page, query), connectMs, readMs)

    internal fun vlcRelayHeld(record: PairedCredential, page: String, query: String, connectMs: Int = 4000): String =
        relayCallBound(record.host, record.port, record.token, "/vlc/relay",
            relayBody(page, query), connectMs, 4000, record)

    internal fun vlcItemCommand(record: PairedCredential, command: String, stamp: String, pauseIntent: String?): String {
        val body = JSONObject().put("page", "status.json").put("query", command).put("tapStamp", stamp)
        if (pauseIntent != null) body.put("pauseIntent", pauseIntent)
        return relayCallBound(record.host, record.port, record.token, "/vlc/item-control", body, 4000, 4000, record)
    }

    /** Serving decisions require explicit status from the very helper that received the stream. */
    internal fun vlcStatusHeld(record: PairedCredential): JSONObject {
        val body = JSONObject().put("page", "status.json").put("query", "")
        return JSONObject(relayCallBound(record.host, record.port, record.token, "/vlc/relay", body, 1500, 4000, record))
    }

    internal fun streamReceiverState(record: PairedCredential): String? {
        val json = vlcStatusHeld(record)
        if (pairingSource()?.encode() != record.encode()) return null
        return json.opt("state") as? String
    }

    internal fun playStreamBound(record: PairedCredential, url: String, pinHex: String, subs: List<String>, name: String?, beforeSend: () -> Unit = {}): String? {
        val body = JSONObject().put("url", url).put("pin", pinHex).put("subs", org.json.JSONArray(subs))
            .apply { if (!name.isNullOrBlank()) put("name", name) }
        var episode: String? = null
        relayCallBound(record.host, record.port, record.token, "/vlc/play-stream", body, 4000, 25000, record,
            responseIdentity = { episode = it }, beforeSend = beforeSend)
        return episode
    }

    /** Play a movie held on this phone: the PC fetches it over the stream server's pinned key and VLC gets a loopback address.
     *  [name] is the file name he saved on the phone: the PC asks VLC to show it as the item
     *  title (:meta-title). VLC honors it when the file carries no embedded title tag; a file's
     *  own tag always wins (verified against a real VLC 3.0.x), so tagged files are unchanged. */
    fun playStream(url: String, pinHex: String, subs: List<String>, name: String? = null, connectMs: Int = 4000, readMs: Int = 25000): String =
        relayCall("/vlc/play-stream",
            JSONObject().put("url", url).put("pin", pinHex).put("subs", org.json.JSONArray(subs))
                .apply { if (!name.isNullOrBlank()) put("name", name) }, connectMs, readMs)

    /** Let OkHttp pool the socket (keep-alive); disconnect() forced a fresh TCP handshake on every
     * mouse batch, which is what made the pointer lurch. Consuming the response lets the pool reuse it. */
    private fun releaseQuietly(c: HttpURLConnection) {
        try { c.inputStream.use { it.readBytes() } } catch (_: Exception) {
            try { c.errorStream?.use { it.readBytes() } } catch (_: Exception) {}
        }
    }

    /** Subfolders anywhere on the PC (drives when path is empty), so the folder picker
     * works with VLC closed. Folder names only - the PC never sends files. */
    fun browse(host: String, port: Int, token: String, path: String, expectedRecord: PairedCredential? = null): List<String> {
        val enc = java.net.URLEncoder.encode(path, "UTF-8")
        val json = get(host, port, "/browse?path=$enc", token, expectedRecord = expectedRecord)
        val arr = json.getJSONArray("entries")
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) out.add(arr.getJSONObject(i).getString("name"))
        return out
    }

    /** Subtitle-only bounded transport. Cleanup closes rather than draining an untrusted body. */
    private fun subtitleRequest(host: String, port: Int, token: String, path: String, body: JSONObject? = null, timeoutMs: Int = 6000, expectedRecord: PairedCredential? = null): JSONObject {
        val c = secureOpen(host, port, path, token, minOf(timeoutMs, 5000), timeoutMs, expectedRecord)
        val deadline = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
        val stopper = deadline.schedule({ c.disconnect() }, timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
        try {
            c.connectTimeout = minOf(timeoutMs, 5000); c.readTimeout = timeoutMs
            c.instanceFollowRedirects = false
            if (body != null) {
                c.requestMethod = "POST"; c.doOutput = true; c.setRequestProperty("Content-Type","application/json")
                val bytes = body.toString().toByteArray(Charsets.UTF_8); c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }
            val code = c.responseCode
            if (code == 404) throw MissingRoute()
            if (code == 401 || code == 403) throw BadToken("The PC rejected the pairing token.")
            if (c.contentLengthLong > 524288) throw Unreachable("Subtitle response too large.")
            val out = java.io.ByteArrayOutputStream()
            (if (code in 200..299) c.inputStream else c.errorStream).use { input ->
                requireNotNull(input)
                val buf = ByteArray(4096)
                while (true) {
                    val n = input.read(buf); if (n < 0) break
                    if (out.size() + n > 524288) throw Unreachable("Subtitle response too large.")
                    out.write(buf,0,n)
                }
            }
            val result = JSONObject(out.toString("UTF-8"))
            if (code !in 200..299) {
                if (!result.optBoolean("unknown", true)) throw SubtitleRejected(result.optString("error","Selection unavailable"), code, result.optBoolean("partial"))
                throw Unreachable("Couldn't confirm the subtitle change.")
            }
            return result
        } finally { stopper.cancel(false); c.disconnect(); deadline.shutdownNow() }
    }

    data class SubtitleFile(val id: String, val name: String, val trackIds: List<Int> = emptyList())
    data class SubtitleFolder(val mediaId: String, val files: List<SubtitleFile>, val unavailable: Boolean, val truncated: Boolean = false)
    fun subtitleFiles(host: String, port: Int, token: String, expectedRecord: PairedCredential? = null): SubtitleFolder {
        val json = subtitleRequest(host, port, token, "/subtitles/list", expectedRecord = expectedRecord)
        val arr = json.getJSONArray("files")
        require(arr.length() <= 200) { "Too many subtitle files" }
        return SubtitleFolder(json.optString("mediaId"), (0 until arr.length()).map {
            val item = arr.getJSONObject(it)
            require(item.getString("name").length <= 255 && item.getString("id").length <= 64)
            val ids = item.optJSONArray("trackIds")
            require((ids?.length() ?: 0) <= 200)
            SubtitleFile(item.getString("id"), item.getString("name"), if (ids == null) emptyList() else (0 until ids.length()).map { ids.getInt(it) })
        }, json.optBoolean("unavailable"), json.optBoolean("truncated"))
    }
    fun loadSubtitle(host: String, port: Int, token: String, mediaId: String, id: String, expectedRecord: PairedCredential? = null, tapStamp: String? = null): Boolean {
        val json = subtitleRequest(host,port,token,if (tapStamp == null) "/subtitles/load" else "/subtitles/load-item",JSONObject().put("mediaId",mediaId).put("id",id).put("tapStamp",tapStamp),55000, expectedRecord)
        return json.optBoolean("ok") && !json.optBoolean("woke")
    }

    fun subtitleMedia(host: String, port: Int, token: String, expectedRecord: PairedCredential? = null): String =
        subtitleRequest(host,port,token,"/subtitles/media", expectedRecord = expectedRecord).getString("mediaId")

    /** False only for an explicit missing route. Never bypass an in-flight helper
     * operation with a direct VLC command after a timeout or an auth failure. */
    fun selectSubtitle(host: String, port: Int, token: String, trackId: Int, mediaId: String = "", expectedRecord: PairedCredential? = null, tapStamp: String? = null): Boolean = try {
        val json = subtitleRequest(host,port,token,if (tapStamp == null) "/subtitles/select" else "/subtitles/select-item",JSONObject().put("trackId",trackId).put("mediaId",mediaId).put("tapStamp",tapStamp),50000, expectedRecord)
        if (json.optBoolean("woke")) throw Unreachable("Screen woken. Tap the subtitle again.")
        if (!json.optBoolean("ok")) throw Unreachable("Couldn't change subtitles.")
        true
    } catch (_: MissingRoute) { false }

    /** The movies folder as set on the PC; null when the helper can't be asked (too old or down). */
    fun getMoviesFolder(host: String, port: Int, token: String): String? = try {
        get(host, port, "/config", token).optString("moviesFolder", "")
    } catch (e: Exception) { null }

    /** Strict variant: throws on read failure. Blank means the PC provably has no
     *  folder configured - unlike a null from [getMoviesFolder], which also covers
     *  "could not read", and must never be treated as permission to overwrite. */
    fun getMoviesFolderStrict(host: String, port: Int, token: String): String =
        get(host, port, "/config", token).optString("moviesFolder", "")

    internal fun getMoviesFolderHeld(record: PairedCredential): String =
        get(record.host, record.port, "/config", record.token, expectedRecord = record).getString("moviesFolder")

    /** One level of the PC's movies folder, listed by the helper (works with VLC closed). */
    fun listMovies(host: String, port: Int, token: String, relPath: String, expectedRecord: PairedCredential? = null): List<Pair<String, Boolean>> {
        val enc = java.net.URLEncoder.encode(relPath, "UTF-8")
        val json = get(host, port, "/movies/list?path=$enc", token, expectedRecord = expectedRecord)
        val out = mutableListOf<Pair<String, Boolean>>()
        val arr = json.getJSONArray("entries")
        for (i in 0 until arr.length()) {
            val e = arr.getJSONObject(i)
            out.add(e.getString("name") to e.getBoolean("dir"))
        }
        return out
    }

    /** Ask the helper to start VLC with this file (folder-relative path).
     * [resume] null = ask if a saved place exists; true = resume; false = start over.
     * Returns the raw response JSON; the caller checks "ask" (saved place found),
     * "ok" (playing), or "detail" (error text). */
    fun playMovie(host: String, port: Int, token: String, relPath: String, httpPort: Int, httpPassword: String, fullscreen: Boolean, resume: Boolean? = null, expectedRecord: PairedCredential? = null): JSONObject {
        val body = JSONObject()
            .put("path", relPath).put("httpPort", httpPort).put("httpPassword", httpPassword).put("fullscreen", fullscreen)
        if (resume != null) body.put("resume", resume)
        return JSONObject(postForBody(host, port, "/movies/play", body, token, 25000, expectedRecord = expectedRecord))
    }

    /** post() that returns the response body (/movies/play answers carry the resume question). */
    private fun postForBody(host: String, port: Int, path: String, body: JSONObject, token: String, timeoutMs: Int = 5000, expectedRecord: PairedCredential? = null): String {
        val c = secureOpen(host, port, path, token, timeoutMs, timeoutMs, expectedRecord)
        try {
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { os: OutputStream -> os.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val text = (if (c.responseCode in 200..299) c.inputStream else c.errorStream)
                ?.use { s: InputStream -> s.readBytes().toString(Charsets.UTF_8) } ?: ""
            when (c.responseCode) {
                in 200..299 -> return text
                else -> throw failure(c, text)
            }
        } catch (e: BadToken) { throw e }
        catch (e: Unreachable) { throw e }
        catch (e: ConnectTimeout) { throw e }
        catch (e: java.net.SocketTimeoutException) { throw ConnectTimeout(NO_PC) }
        catch (e: java.net.ConnectException) { throw ConnectTimeout(NO_PC) }
        catch (e: java.net.UnknownHostException) { throw ConnectTimeout(NO_PC) }
        catch (e: Exception) { throw mapFailure(e) }
        finally { releaseQuietly(c) }
    }

    /** Hand the VLC web-remote password to the PC so it can write vlcrc (needs VLC closed).
     * Returns the skip reason ("vlc running") when the PC deferred it; null when written.
     * The PC retries the write by itself when VLC closes. */
    fun setupVlc(host: String, port: Int, token: String, password: String): String? {
        val resp = JSONObject(postForBody(host, port, "/vlc/setup", JSONObject().put("password", password), token))
        return if (resp.optBoolean("ok")) null else resp.optString("reason").ifBlank { null }
    }

    /** Keep-awake preference for the PC. Best-effort: helpers that don't know the key
     * leave the movies folder untouched (a missing moviesFolder fails before anything is
     * written) and ignore it. */
    fun setKeepAwake(host: String, port: Int, token: String, keepAwake: Boolean) =
        post(host, port, "/config", JSONObject().put("keepAwake", keepAwake), token)

    /** Read the shared settings back. Helpers without volumeOsd leave the key absent. */
    fun getConfig(host: String, port: Int, token: String): JSONObject =
        get(host, port, "/config", token)

    /** Toggle the PC volume overlay. Helpers without it ignore the unknown config key. */
    fun setVolumeOsd(host: String, port: Int, token: String, on: Boolean) =
        post(host, port, "/config", JSONObject().put("volumeOsd", on), token)

    internal fun configHeld(record: PairedCredential): JSONObject =
        get(record.host, record.port, "/config", record.token, expectedRecord = record)

    internal fun setConfigFlagHeld(record: PairedCredential, key: String, value: Boolean) {
        require(key == "keepAwake" || key == "volumeOsd")
        post(record.host, record.port, "/config", JSONObject().put(key, value), record.token, expectedRecord = record)
    }

    /** Save the movies folder on the PC (the helper owns it; both sides can set it). */
    fun setMoviesFolder(host: String, port: Int, token: String, folder: String) =
        post(host, port, "/config", JSONObject().put("moviesFolder", folder), token)

    /** A folder choice is bound to the exact secure pairing that produced its listing. */
    internal fun setMoviesFolderHeld(held: PairedCredential, folder: String) =
        post(held.host, held.port, "/config", JSONObject().put("moviesFolder", folder), held.token, expectedRecord = held)

    /**
     * Trade a one-time code (shown on the PC) for the long-lived pairing token.
     * Returns the token and the PC's name.
     */
    /** What a successful pairing returns. vlcPassword/vlcPending exist on helper 1.7+:
     *  the PC generates the VLC password and hands it over with the pair. An old helper
     *  leaves them null/false and the phone falls back to the manual password card. */
    data class PairResult(val token: String, val name: String, val vlcPassword: String?, val vlcPending: Boolean)

    internal fun parsePairJson(text: String): PairResult {
        val o = JSONObject(text)
        val pw = o.optString("vlcPassword", "").ifBlank { null }
        return PairResult(o.getString("token"), o.optString("name", "PC"), pw, o.optBoolean("vlcPending", false))
    }

    /** The old plain-HTTP pairing is removed. Nothing is sent; the secure pairing below replaces it. */
    fun pair(host: String, port: Int, code: String): PairResult = throw NotPairedSecurely()

    /** Secure first pairing over HTTPS: the key seen on THIS response is the one proven by [proof]. pcId is the local identity the key is remembered under. */
    class SecurePairResult(val result: PairResult, val proof: SecureHttp.BoundPin, val pcId: String)

    fun pairSecure(host: String, port: Int, code: String, pcId: String = PairedCredential.newPcId()): SecurePairResult {
        val link = SecureHttp.open(PinPolicy(emptyMap()), pcId, host, port, "/pair", true)
        val c = link.connection
        try {
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(JSONObject().put("code", code.trim()).toString().toByteArray(Charsets.UTF_8)) }
            val rc = link.responseCode()
            val bound = link.readBound() ?: throw Unreachable("The PC could not be verified. Pair again.")
            val text = bound.body
            if (rc == 200) {
                // The token is taken from the body this link read and bound to its key; nothing else can supply it.
                var parsed: PairResult? = null
                val proof = bound.pin { body -> parsePairJson(body).also { parsed = it }.token }
                return SecurePairResult(parsed!!, proof, pcId)
            }
            val detail = try { JSONObject(text).optString("detail") } catch (e: Exception) { "" }
            val fallback = when (rc) {
                401, 403 -> "Wrong code. Check the code on the PC and try again."
                410 -> "That code expired - press Pair again in the ${HelperWire.PRODUCT} window on the PC."
                429 -> "Too many tries. Press Pair again in the ${HelperWire.PRODUCT} window on the PC."
                409 -> "That PC already has too many phones paired. Remove one in the ${HelperWire.PRODUCT} window first."
                else -> "Pairing failed (error $rc)."
            }
            throw BadPairCode(if (detail.isNotBlank()) detail else fallback)
        } catch (e: BadPairCode) { throw e }
        catch (e: Unreachable) { throw e }
        catch (e: Exception) { throw mapFailure(e) }
        finally { releaseQuietly(c) }
    }

    /** The PC's attestation for the automatic setup check: is the phone's VLC password
     * the live one in vlcrc (configured), or is a write waiting for VLC to close (pending)?
     * A green Done is grounded in this, never in a network error alone. */
    data class VlcSetupStatus(val configured: Boolean, val pending: Boolean, val vlcAuth: String?)

    fun vlcSetupStatus(host: String, port: Int, token: String): VlcSetupStatus =
        parseVlcSetupStatus(get(host, port, "/vlc/setup-status", token))

    internal fun vlcSetupStatusHeld(record: PairedCredential): VlcSetupStatus =
        parseVlcSetupStatus(get(record.host, record.port, "/vlc/setup-status", record.token, expectedRecord = record))

    private fun parseVlcSetupStatus(body: JSONObject): VlcSetupStatus = body.let {
            VlcSetupStatus(it.optBoolean("configured"), it.optBoolean("pending"),
                it.optString("vlcAuth").ifBlank { null })
        }

    /** The one-shot adoption fetch (automatic-first setup): the PC's VLC password,
     *  served once per paired phone. A null may mean refusal, no answer or an invalid
     *  reply. Only a recorded 410 proves the grant was spent. */
    /** HTTP status of the last /vlc/adopt fetch that produced no password: 410 means the
     *  one-shot grant is SPENT (a retry can never clear it); anything else, or 0 for no
     *  answer, is transient. Lets callers branch wording without a second call. */
    @Volatile internal var lastAdoptNoPasswordStatus: Int? = null

    fun adoptVlcPassword(host: String, port: Int, token: String, requestId: String): String? =
        adoptVlcPasswordAt(host, port, token, requestId, null) { true }

    internal fun adoptVlcPasswordHeld(record: PairedCredential, requestId: String, admitSend: () -> Boolean): String? =
        adoptVlcPasswordAt(record.host, record.port, record.token, requestId, record, admitSend)

    private fun adoptVlcPasswordAt(host: String, port: Int, token: String, requestId: String,
                                   expectedRecord: PairedCredential?, admitSend: () -> Boolean): String? {
        val (status, o) = postJsonWithStatus(host, port, "/vlc/adopt", token,
            JSONObject().put("requestId", requestId), expectedRecord, admitSend)
        val pw = o?.optString("password", "")?.ifBlank { null }
        if (pw == null) lastAdoptNoPasswordStatus = status
        return pw
    }

    /** Confirm the password is stored: spends the one-shot grant for good. */
    fun ackVlcAdoption(host: String, port: Int, token: String, requestId: String): Boolean =
        postJson(host, port, "/vlc/adopt", token, JSONObject().put("requestId", requestId).put("ack", true)) != null

    internal fun ackVlcAdoptionHeld(record: PairedCredential, requestId: String, admitSend: () -> Boolean): Boolean =
        postJsonWithStatus(record.host, record.port, "/vlc/adopt", record.token,
            JSONObject().put("requestId", requestId).put("ack", true), record, admitSend).second != null

    /** POST a JSON body with the pairing token; null on any refusal (401/404/409/410) or error. */
    private fun postJson(host: String, port: Int, path: String, token: String, body: JSONObject): JSONObject? =
        postJsonWithStatus(host, port, path, token, body).second

    /** Same POST, but the HTTP status travels with the body: (status, body), status 0 when no
     *  answer arrived at all, body null on any refusal or error. */
    private fun postJsonWithStatus(host: String, port: Int, path: String, token: String, body: JSONObject,
                                   expectedRecord: PairedCredential? = null,
                                   admitSend: () -> Boolean = { true }): Pair<Int, JSONObject?> {
        val c = try { secureOpen(host, port, path, token, expectedRecord = expectedRecord) } catch (e: Exception) { return 0 to null }
        try {
            c.connectTimeout = 4000; c.readTimeout = 4000
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            val encoded = body.toString().toByteArray(Charsets.UTF_8)
            // Last app-local admission. The connection is still bound to held
            // A; a later pairing replacement cannot retarget admitted bytes.
            if (!admitSend()) return 0 to null
            c.outputStream.use { it.write(encoded) }
            val status = try { c.responseCode } catch (e: Exception) { 0 }
            if (status !in 200..299) return status to null
            val text = c.inputStream.use { s: InputStream -> s.readBytes().toString(Charsets.UTF_8) }
            return status to JSONObject(text)
        } catch (e: Exception) { if (e is KeyChanged || isKeyMismatch(e)) throw KeyChanged(); return 0 to null }
        finally { releaseQuietly(c) }
    }

    /** Find helpers on the network. Waits up to [waitMs] for replies. */
    fun discover(waitMs: Int = 1500): List<DiscoveredHelper> = discoverRaw(REPLY_MAGIC, waitMs)

    /** Same broadcast, any reply identity (Zephyr Player answers with its own
     *  magic). [targets] override exists for loopback tests only. */
    internal fun discoverRaw(replyMagic: String, waitMs: Int = 1500, targets: List<InetAddress>? = null, port: Int = DISCOVERY_PORT): List<DiscoveredHelper> {
        val found = LinkedHashMap<String, DiscoveredHelper>()
        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket()
            sock.broadcast = true
            sock.soTimeout = 250
            val payload = DISCOVER_MAGIC.toByteArray(Charsets.UTF_8)
            val targets = targets ?: broadcastTargets()
            val deadline = System.currentTimeMillis() + waitMs
            var sends = 0
            while (System.currentTimeMillis() < deadline) {
                // Six rounds to every broadcast address: routers drop lone broadcasts in both directions.
                if (sends < 6) {
                    for (t in targets) {
                        try { sock.send(DatagramPacket(payload, payload.size, t, port)) } catch (e: Exception) {}
                    }
                    sends++
                }
                try {
                    val buf = ByteArray(1024)
                    val reply = DatagramPacket(buf, buf.size)
                    sock.receive(reply)
                    val text = String(reply.data, 0, reply.length, Charsets.UTF_8)
                    val parts = text.split("|")
                    if (parts.size >= 3 && parts[0] == replyMagic) {
                        val port = parts[2].toIntOrNull() ?: DEFAULT_PORT
                        val host = reply.address.hostAddress ?: continue
                        found[host] = DiscoveredHelper(host, port, parts[1])
                    }
                } catch (e: java.net.SocketTimeoutException) { /* keep waiting */ }
            }
        } catch (e: Exception) { /* no network, no discovery */ }
        finally { sock?.close() }
        return found.values.toList()
    }

    /** 255.255.255.255 plus each interface's own subnet broadcast - some routers only pass one of them. */
    private fun broadcastTargets(): List<InetAddress> {
        val out = LinkedHashSet<InetAddress>()
        try { out.add(InetAddress.getByName("255.255.255.255")) } catch (e: Exception) {}
        try {
            val ifs = java.net.NetworkInterface.getNetworkInterfaces() ?: return out.toList()
            for (ni in ifs) {
                try { if (!ni.isUp || ni.isLoopback) continue } catch (e: Exception) { continue }
                for (ia in ni.interfaceAddresses) ia.broadcast?.let { out.add(it) }
            }
        } catch (e: Exception) {}
        return out.toList()
    }

    /** One ordered path: the live socket (wss) when it is open, pinned HTTPS when it is not -
     * never a per-frame mix of the two (mixed frames are ordered only per channel, and
     * interleaving them can reorder moves against clicks). A full socket queue drops the
     * frame instead of reordering it; the next move delta supersedes it. */
    private fun frame(host: String, port: Int, token: String, json: JSONObject, path: String, timeoutMs: Int = 5000) {
        val l = live
        if (l != null && l.open) {
            if (l.send(json)) Diag.wsSends.incrementAndGet() else Diag.wsDrops.incrementAndGet()
            return
        }
        Diag.httpFallbacks.incrementAndGet()
        post(host, port, path, json, token, timeoutMs)
    }

    fun move(host: String, port: Int, token: String, dx: Float, dy: Float) =
        frame(host, port, token, JSONObject().put("cmd", "move").put("dx", dx.toDouble()).put("dy", dy.toDouble()), "/mouse/move", 2500)

    /** button: "left" or "right". down=true presses, down=false releases. Frames are
     * ordered, so a click sent after moves on the live connection lands after them. */
    fun button(host: String, port: Int, token: String, button: String, down: Boolean) =
        frame(host, port, token, JSONObject().put("cmd", "button").put("button", button).put("down", down), "/mouse/button")

    /** Buttons must use the same full record whether using the matching live socket or HTTPS. */
    internal fun buttonHeld(record: PairedCredential, button: String, down: Boolean): Boolean {
        val payload = JSONObject().put("cmd", "button").put("button", button).put("down", down)
        val socket = live
        val queued = socket?.sendFor(record, payload)
        if (queued != null) {
            if (queued) Diag.wsSends.incrementAndGet() else Diag.wsDrops.incrementAndGet()
            return queued
        }
        Diag.httpFallbacks.incrementAndGet()
        post(record.host, record.port, "/mouse/button", payload, record.token, expectedRecord = record)
        return true
    }

    fun scroll(host: String, port: Int, token: String, dy: Float) =
        frame(host, port, token, JSONObject().put("cmd", "scroll").put("dy", dy.toDouble()), "/mouse/scroll", 2500)

    /** Pinch zoom, sent to the PC as Ctrl + mouse wheel. delta > 0 zooms in. */
    fun zoom(host: String, port: Int, token: String, delta: Float) =
        frame(host, port, token, JSONObject().put("cmd", "zoom").put("delta", delta.toDouble()), "/mouse/zoom", 2500)

    /** Windows system volume, 0-100, and mute. Throws Unreachable when the helper does not answer. */
    /** The /volume/get answer: Windows volume 0-100, mute, and the PC update the helper says
     *  is waiting (null when none is, or when the helper predates the field). */
    class VolumeReading(val volume: Int, val mute: Boolean, val updateVersion: String?)

    /** Response parsing, separate from the network so unit tests can pin the shapes. */
    internal fun parseVolumeReading(text: String): VolumeReading {
        val o = JSONObject(text)
        return VolumeReading(
            o.getInt("volume"),
            o.getBoolean("mute"),
            if (o.isNull("updateVersion")) null else o.optString("updateVersion", null)?.ifBlank { null },
        )
    }

    /** Windows system volume, 0-100, and mute. Throws Unreachable when the helper does not answer. */
    fun volumeGet(host: String, port: Int, token: String, expectedRecord: PairedCredential? = null): VolumeReading {
        val c = secureOpen(host, port, "/volume/get", token, 1500, 5000, expectedRecord)
        try {
            c.connectTimeout = 1500; c.readTimeout = 5000
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            // Connect explicitly so a dead PC (connect timeout) is told apart from an error answer.
            try { c.connect() } catch (e: java.net.SocketTimeoutException) { throw ConnectTimeout(NO_PC) }
            c.outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
            if (c.responseCode == 401) throw BadToken("phone no longer paired")
            if (c.responseCode !in 200..299) {
                val detail = try {
                    c.errorStream?.use { JSONObject(it.readBytes().toString(Charsets.UTF_8)).optString("detail") }?.takeIf { it.isNotBlank() }
                } catch (e: Exception) { null }
                throw Unreachable(detail ?: "The PC could not report its volume (error ${c.responseCode}).")
            }
            val text = c.inputStream.use { s: InputStream -> s.readBytes().toString(Charsets.UTF_8) }
            return parseVolumeReading(text)
        } catch (e: Unreachable) { throw e }
        catch (e: ConnectTimeout) { throw e }
        catch (e: BadToken) { throw e }
        catch (e: Exception) { throw mapFailure(e) }
        finally { releaseQuietly(c) }
    }

    fun volumeSet(host: String, port: Int, token: String, percent: Int, expectedRecord: PairedCredential? = null) =
        post(host, port, "/volume/set", JSONObject().put("volume", percent), token, expectedRecord = expectedRecord)

    fun volumeMute(host: String, port: Int, token: String, mute: Boolean, expectedRecord: PairedCredential? = null) =
        post(host, port, "/volume/mute", JSONObject().put("mute", mute), token, expectedRecord = expectedRecord)

    /** True when the PC's screen is dark - or when we can't find out, which includes an
     * unreachable helper AND an unpaired phone (fail-safe: the tap becomes wake-only
     * rather than firing blind; without a pairing there is no way to know the screen,
     * so the strict rule is never to send the original action on an unknown state). */
    fun screenIsDark(host: String, port: Int, token: String, expectedRecord: PairedCredential? = null): Boolean {
        if (token.isBlank()) return true
        return try {
            get(host, port, "/screen-state", token, 1500, expectedRecord).optBoolean("dark", true)
        } catch (e: Exception) { true }
    }

    /** Ask the PC to bring its screen back (its idle timer shut it off). Fire-and-forget;
     * failure means nothing - the laptop may simply be off. */
    fun wakeDisplay(host: String, port: Int, token: String, expectedRecord: PairedCredential? = null) {
        if (token.isBlank()) return
        try { post(host, port, "/wake-display", JSONObject(), token, 1500, expectedRecord) } catch (_: Exception) {}
    }

    /** A named key: "enter", "backspace", "escape", "space", "tab", "up", "down", "left", "right". */
    fun key(host: String, port: Int, token: String, key: String) =
        post(host, port, "/key", JSONObject().put("key", key), token)

    /** Type literal text. */
    fun typeText(host: String, port: Int, token: String, text: String) =
        post(host, port, "/type", JSONObject().put("text", text), token)
}
