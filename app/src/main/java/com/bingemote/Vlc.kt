package com.bingemote

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** One subtitle track from VLC's stream list. [id] is the stream number VLC's subtitle_track command takes. */
data class SubTrack(val id: Int, val name: String, val selected: Boolean)

data class VlcStatus(
    /** playing, paused or stopped. */
    val state: String,
    val title: String,
    val timeSec: Long,
    val lengthSec: Long,
    /** VLC's raw volume, 256 = 100%. */
    val volumeRaw: Int,
    val fullscreen: Boolean,
    val subtitleTracks: List<SubTrack>,
    /** The input URL VLC reports for the current item (meta "url"). "" when VLC omits it. */
    val inputUrl: String = "",
    /** The helper's ownership word for a phone-relay item: true = this app's helper registered
     *  it, false = another authenticated pairing did (proven foreign). Null is unknown.
     *  Unmarked PC-local media still works; an unproven phone relay cannot claim active UI. */
    val relayOwned: Boolean? = null,
    val ownedRelayTitle: String? = null,
    val playbackTransition: Boolean = false,
    val tapStamp: String? = null,
) {
    val playing: Boolean get() = state.equals("playing", ignoreCase = true)
    /** Proven to be another app's phone stream: only ever true on the helper's explicit
     *  say-so, never guessed from the URL shape alone. */
    val foreignRelay: Boolean get() = relayOwned == false
    val suppressPlayback: Boolean get() = foreignRelay || playbackTransition || (relayOwned == null && Vlc.isPhoneRelay(inputUrl))
    val volumePct: Int get() = Math.round(volumeRaw * 100f / 256f)
    val remainingSec: Long get() = (lengthSec - timeSec).coerceAtLeast(0)
}

data class BrowseItem(
    val name: String,
    val isDir: Boolean,
    val path: String,
    val uri: String,
    val sizeBytes: Long,
)

/**
 * Client for VLC's built-in HTTP interface. Plain HTTP on the home network, Basic auth
 * with an empty username and the interface password. Commands and fields follow VLC's own
 * requests README and lua source (3.0.x branch).
 */
object Vlc {
    /** VLC's volume scale: 256 = 100%. We cap the remote at 100%. */
    const val VOLUME_100 = 256
    /** One volume button step: 5% in VLC units. */
    const val VOLUME_STEP = 13

    class Unreachable(val msg: String) : Exception(msg)
    class BadAuth(val msg: String) : Exception(msg)
    /** VLC answered, but with an error - NOT a connection failure. [code] is the helper's HTTP
     *  status when one exists (400 = the helper's allow-list refused the page). */
    open class VlcError(val msg: String, val code: Int = 0) : Exception(msg)
    /** The PC's plain reason a phone stream could not start (shown to the user as is). */
    class PcStreamError(msg: String, code: Int) : VlcError(msg, code)
    /** The connect itself timed out: VLC (or the PC) is gone; retrying just doubles the wait. */
    class ConnectTimeout(val msg: String) : Exception(msg)

    private fun encode(v: String) = URLEncoder.encode(v, "UTF-8")

    /** One VLC web-interface request, sent through the PC's helper over the pinned TLS channel. The phone never
     *  opens a connection to VLC's own port and never holds the VLC password. */
    private fun relayGet(page: String, query: String, timeoutMs: Int = 4000, connectMs: Int = timeoutMs): String {
        return viaHelper { transport(page, query, connectMs, timeoutMs) }
    }

    private fun <T> viaHelper(block: () -> T): T {
        try { return block() }
        catch (e: BadAuth) { throw e }
        catch (e: VlcError) { throw e }
        catch (e: ConnectTimeout) { throw e }
        catch (e: Unreachable) { throw e }
        catch (e: HelperClient.Unreachable) { throw Unreachable(e.msg) }
        catch (e: HelperClient.BadToken) { throw Unreachable("The PC rejected the pairing token.") }
        catch (e: Exception) { throw Unreachable(e.message ?: "Could not reach VLC.") }
    }

    /** Hands a phone-hosted stream to the PC (replaceable by tests). */
    @Volatile internal var streamTransport: (url: String, subs: List<String>, name: String?) -> String =
        { url, subs, name -> HelperClient.playStream(url, MediaControlsStream.identityPin(), subs, name) }

    /** The one way requests leave the phone (replaceable by tests). */
    @Volatile internal var transport: (page: String, query: String, connectMs: Int, readMs: Int) -> String =
        { page, query, connectMs, readMs -> HelperClient.vlcRelay(page, query, connectMs, readMs) }

    // host, port and password are kept in the signatures so callers do not change; they are not used any more.
    fun status(host: String, port: Int, password: String): VlcStatus {
        fun pairingKey() = HelperClient.pairingSource()?.encode()
        val key = pairingKey()
        fun checkPairing() {
            if (key != pairingKey()) throw Unreachable("The PC pairing changed.")
        }
        return readStatus(key) { page ->
            checkPairing()
            relayGet(page, "", connectMs = 1500).also { checkPairing() }
        }.also { checkPairing() }
    }

    internal fun statusHeld(record: PairedCredential): VlcStatus = readStatus(record.encode()) { page ->
        viaHelper { HelperClient.vlcRelayHeld(record, page, "", connectMs = 1500) }
    }

    private fun readStatus(identity: String?, readPage: (String) -> String): VlcStatus {
        val (epoch, readOrder) = synchronized(this) {
            if (identity != cachePairing) resetPlaylistCache(identity)
            cacheEpoch to ++playlistReadOrder
        }
        val obj = JSONObject(readPage("status.json"))
        val st = parseStatus(obj)
        // VLC's status metadata can omit the MRL or change its title while the movie plays.
        // Only the current playlist item can identify a phone relay and its owner.
        val cur = currentInputUriCached(obj, epoch, readOrder, readPage) ?: return st.copy(playbackTransition = true)
        val plid = obj.optLong("currentplid", Long.MIN_VALUE)
        if (cur.itemId != null && plid != Long.MIN_VALUE && cur.itemId != plid)
            return st.copy(playbackTransition = true)
        if (cur.uri.isBlank()) return if (st.state.equals("playing", true) || st.state.equals("paused", true))
            st.copy(playbackTransition = true) else st
        return st.copy(inputUrl = cur.uri, relayOwned = cur.own, ownedRelayTitle = cur.title, tapStamp = cur.tapStamp)
    }

    // These fields share this monitor. Scope the cache by the full paired credential, not
    // just PC ID: re-pairing to the same PC can change which token owns the same VLC item.
    private var playlistUsable = true
    private var cachePairing: String? = null
    private var cacheEpoch = 0L
    private var playlistReadOrder = 0L
    private var lastAppliedRead = 0L
    private var lastPlid = Long.MIN_VALUE
    private var lastInput = CurrentInput("", null)

    internal fun resetPlaylistStateForTests() = synchronized(this) {
        resetPlaylistCache(null)
    }

    private fun resetPlaylistCache(pairing: String?) {
        playlistUsable = true
        cachePairing = pairing
        cacheEpoch++
        lastPlid = Long.MIN_VALUE
        lastInput = CurrentInput("", null)
    }

    /** No ownership word means the helper could not classify the item or is older. */
    internal data class CurrentInput(val uri: String, val own: Boolean?, val title: String? = null, val itemId: Long? = null, val tapStamp: String? = null)

    private fun currentInputUriCached(statusObj: JSONObject, epoch: Long, readOrder: Long, readPage: (String) -> String): CurrentInput? {
        val noInput = CurrentInput("", null)
        val plid = statusObj.optLong("currentplid", Long.MIN_VALUE)
        synchronized(this) {
            if (epoch != cacheEpoch || readOrder < lastAppliedRead) return null
            if (statusObj.optString("state", "").equals("stopped", ignoreCase = true)) {
                lastAppliedRead = readOrder
                lastPlid = Long.MIN_VALUE
                lastInput = noInput
                return noInput
            }
            // Ownership can change without a VLC playlist ID change. Re-read every relay
            // poll, even when the last successful response established a foreign item.
            if (plid != Long.MIN_VALUE && plid == lastPlid && lastInput.uri.isNotBlank() &&
                !PHONE_RELAY_URL.matches(lastInput.uri) && lastInput.tapStamp == null) {
                lastAppliedRead = readOrder
                return lastInput
            }
            if (!playlistUsable) return noInput
        }
        var refused = false
        val cur = try {
            currentInputUri(readPage)
        } catch (e: VlcError) {
            refused = e.code == 400
            noInput
        } catch (e: Exception) { noInput }
        return synchronized(this) {
            // A slower screen or notification poll must not displace newer evidence or
            // turn its old response into a playable UI after another poll changed the item.
            if (epoch != cacheEpoch || readOrder < lastAppliedRead) return@synchronized null
            lastAppliedRead = readOrder
            if (cur.itemId != null && cur.itemId != plid && plid != Long.MIN_VALUE) return@synchronized cur
            val sameForeign = plid != Long.MIN_VALUE && plid == lastPlid && lastInput.own == false
            if (sameForeign && (cur.uri.isBlank() || (cur.uri == lastInput.uri && cur.own == null))) {
                // Failure or missing ownership evidence is not proof that it became ours.
                return@synchronized lastInput
            }
            if (refused) playlistUsable = false
            lastPlid = plid
            lastInput = cur
            cur
        }
    }

    /** The playing item's real input URL: the playlist tree's current node carries the MRL VLC
     *  was told to play, which never flips to an embedded tag the way status meta does. */
    private fun currentInputUri(readPage: (String) -> String): CurrentInput {
        val root = JSONObject(readPage("playlist.json"))
        // Helper-filtered shape: the relay URL itself for a phone-served stream, or an opaque
        // "hmac256:..." key for anything else (a file path or a credentialed stream URL never
        // leaves the PC). Either way it is one stable key per playing item. "own" is present
        // only on relay items the helper could classify: true = this helper serves it, false =
        // proven another helper's stream. An ambiguous item (its own evicted route) carries no
        // "own" at all, and neither does an old helper: null keeps the legacy behavior.
        val filtered = root.optString("uri", "")
        if (filtered.isNotBlank()) {
            val own = if (PHONE_RELAY_URL.matches(filtered)) root.opt("own") as? Boolean else null
            val itemId = (root.opt("itemId") as? Number)?.toLong()
            val stamp = (root.opt("tapStamp") as? String)?.takeIf { it.matches(Regex("^[0-9a-f]{64}$")) }
            return CurrentInput(filtered, own, if (own == true) (root.opt("title") as? String)?.takeIf { it.isNotBlank() } else null, itemId, stamp)
        }
        // Raw VLC playlist tree: the first node flagged current in document order. Depth-capped:
        // a hostile or corrupt body cannot recurse without bound (the relay caps bodies at 2 MB).
        return CurrentInput(walkCurrent(root, 0), null)
    }

    private fun walkCurrent(n: Any?, depth: Int): String {
        if (n == null || depth > 32) return ""
        return when (n) {
            is JSONObject -> {
                if (n.optString("current", "") == "current") {
                    val u = n.optString("uri", "")
                    if (u.isNotBlank()) return u
                }
                // "children" first, then the rest: the first flagged node in playlist order wins.
                val r = walkCurrent(n.opt("children"), depth + 1)
                if (r.isNotBlank()) return r
                val keys = n.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k == "children") continue
                    val rr = walkCurrent(n.opt(k), depth + 1)
                    if (rr.isNotBlank()) return rr
                }
                ""
            }
            is JSONArray -> {
                for (i in 0 until n.length()) {
                    val r = walkCurrent(n.opt(i), depth + 1)
                    if (r.isNotBlank()) return r
                }
                ""
            }
            else -> ""
        }
    }

    internal fun relativeSeekCommand(seconds: Int): String = "command=seek&val=${encode(if (seconds >= 0) "+${seconds}s" else "${seconds}s")}"

    internal fun sendItemCommand(record: PairedCredential, status: VlcStatus, command: String, pauseIntent: String? = null) {
        val stamp = status.tapStamp ?: throw Unreachable("The playback item could not be verified.")
        if (status.suppressPlayback) throw Unreachable("Playback is changing.")
        viaHelper {
            try { HelperClient.vlcItemCommand(record, command, stamp, pauseIntent) }
            catch (_: HelperClient.MissingRoute) { throw Unreachable("Update the PC helper to use playback controls.") }
        }
    }

    /** Fire a playback command, e.g. command=pl_pause. */
    fun command(host: String, port: Int, password: String, command: String) {
        relayGet("status.json", command)
    }

    fun togglePause(host: String, port: Int, pw: String) = command(host, port, pw, "command=pl_pause")
    fun toggleFullscreen(host: String, port: Int, pw: String) = command(host, port, pw, "command=fullscreen")

    /** Relative skip in seconds, negative to go back. */
    fun skip(host: String, port: Int, pw: String, seconds: Int) =
        command(host, port, pw, "command=seek&val=${encode(if (seconds >= 0) "+${seconds}s" else "${seconds}s")}")

    /** Absolute seek to [seconds] into the file. */
    fun seekTo(host: String, port: Int, pw: String, seconds: Long) =
        command(host, port, pw, "command=seek&val=${seconds.coerceAtLeast(0)}")

    /** Set VLC's volume in raw units (256 = 100%). */
    fun setVolume(host: String, port: Int, pw: String, raw: Int) =
        command(host, port, pw, "command=volume&val=${raw.coerceIn(0, VOLUME_100 * 2)}")

    internal fun setVolumeHeld(record: PairedCredential, raw: Int) {
        viaHelper { HelperClient.vlcRelayHeld(record, "status.json", "command=volume&val=${raw.coerceIn(0, VOLUME_100 * 2)}") }
    }

    internal fun mixerVolumeHeld(record: PairedCredential): Int = HelperClient.vlcStatusHeld(record).getInt("volume")

    fun setSubtitleTrack(host: String, port: Int, pw: String, trackId: Int) =
        command(host, port, pw, "command=subtitle_track&val=$trackId")

    internal fun setSubtitleTrackHeld(record: PairedCredential, trackId: Int) {
        viaHelper { HelperClient.vlcRelayHeld(record, "status.json", "command=subtitle_track&val=$trackId") }
    }

    /** Play a file on the PC by its VLC uri (from browse). */
    fun playUri(host: String, port: Int, pw: String, uri: String) = playUri(host, port, pw, uri, emptyList())

    /** Play with sidecar subtitles riding as item options (in_play passes each option= to
     *  playlist.add). Network subtitles use input-slave. */
    fun playUri(host: String, port: Int, pw: String, uri: String, subUrls: List<String>, streamName: String? = null) {
        // A movie held on this phone is an https URL of the phone's own stream server: the PC fetches it over the
        // server's pinned key and hands VLC a loopback address, so no media or token crosses the LAN in the clear.
        if (uri.startsWith("https://", ignoreCase = true)) {
            viaHelper { streamTransport(uri, subUrls, streamName) }
            return
        }
        var cmd = "command=in_play&input=${encode(uri)}"
        for (sub in subUrls) cmd += "&option=${encode(":input-slave=$sub")}"
        command(host, port, pw, cmd)
    }

    /** List one folder on the PC. Throws Unreachable when VLC can't read it. */
    fun browse(host: String, port: Int, password: String, dir: String): List<BrowseItem> {
        // VLC treats dir= as a plain filesystem path; a file:/// URI must go in uri=
        // or VLC answers with an HTML error page instead of JSON.
        val param = if (dir.startsWith("file:", ignoreCase = true)) "uri" else "dir"
        return parseBrowse(relayGet("browse.json", "$param=${encode(dir)}"))
    }

    /** Browse through the helper bound to the listing workflow's starting pairing. */
    internal fun browseBound(host: String, helperPort: Int, token: String, dir: String): List<BrowseItem> {
        val param = if (dir.startsWith("file:", ignoreCase = true)) "uri" else "dir"
        return parseBrowse(viaHelper { HelperClient.vlcRelayBound(host, helperPort, token, "browse.json", "$param=${encode(dir)}") })
    }

    internal fun browseHeld(record: PairedCredential, dir: String): List<BrowseItem> {
        val param = if (dir.startsWith("file:", ignoreCase = true)) "uri" else "dir"
        return parseBrowse(viaHelper { HelperClient.vlcRelayHeld(record, "browse.json", "$param=${encode(dir)}") })
    }

    internal fun playPcItemHeld(record: PairedCredential, uri: String) {
        viaHelper { HelperClient.vlcRelayHeld(record, "status.json", "command=in_play&input=${encode(uri)}") }
    }

    private fun parseBrowse(raw: String): List<BrowseItem> {
        val root = JSONObject(raw)
        val el: Any? = root.opt("element")
        val arr: JSONArray = when (el) {
            is JSONArray -> el
            is JSONObject -> el.optJSONArray("_array") ?: JSONArray()
            else -> JSONArray()
        }
        val out = ArrayList<BrowseItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                BrowseItem(
                    name = o.optString("name", ""),
                    isDir = o.optString("type", "") == "dir",
                    path = o.optString("path", ""),
                    uri = o.optString("uri", ""),
                    sizeBytes = o.optLong("size", 0),
                )
            )
        }
        return out
    }

    fun parseStatus(o: JSONObject): VlcStatus {
        var title = ""
        var inputUrl = ""
        val tracks = ArrayList<SubTrack>()
        val info = o.optJSONObject("information")
        val cat = info?.optJSONObject("category")
        if (cat != null) {
            val meta = cat.optJSONObject("meta")
            if (meta != null) {
                title = meta.optString("title", "")
                if (title.isBlank()) title = meta.optString("filename", "")
                if (title.isBlank()) title = meta.optString("now_playing", "")
                // Rarely the input MRL: an embedded tag at best, usually absent. status()
                // overwrites this with the playing item's real uri from playlist.json.
                inputUrl = meta.optString("url", "")
            }
            val keys = cat.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (!k.startsWith("Stream")) continue
                val s = cat.optJSONObject(k) ?: continue
                if (!s.optString("Type", "").equals("Subtitle", ignoreCase = true)) continue
                val id = k.removePrefix("Stream").trim().toIntOrNull() ?: continue
                var name = s.optString("Language", "")
                val desc = s.optString("Description", "")
                if (name.isNotBlank() && desc.isNotBlank() && !desc.equals(name, true)) name = "$name ($desc)"
                if (name.isBlank()) name = desc.ifBlank { "Track ${tracks.size + 1}" }
                val sel = s.optString("selected", "")
                tracks.add(SubTrack(id, name, sel == "1" || sel.equals("true", true)))
            }
            tracks.sortBy { it.id }
        }
        return VlcStatus(
            state = o.optString("state", "stopped"),
            title = title,
            timeSec = o.optLong("time", 0),
            lengthSec = o.optLong("length", 0),
            volumeRaw = o.optInt("volume", 0),
            fullscreen = o.opt("fullscreen")?.toString()?.let { it == "1" || it == "true" } ?: false,
            subtitleTracks = tracks,
            inputUrl = inputUrl,
        )
    }

    /** Loopback relay URL shape the PC helper hands VLC for a phone-served movie (mirrors the
     *  helper's LocalPath, /m/<32 lowercase hex>). Constant for the whole playback, unlike the
     *  title, which flips from the relay id to the file's embedded tag once VLC parses it. */
    private val PHONE_RELAY_URL = Regex("^https?://127\\.0\\.0\\.1:\\d+/m/[0-9a-f]{32}$")
    internal fun isPhoneRelay(uri: String): Boolean = PHONE_RELAY_URL.matches(uri)

    /** Stable identity for \"what's playing\": the input URL when VLC reports it. The title is
     *  display text - for phone-served media it changes seconds into playback, and keying video
     *  identity on it wiped the subtitle pick mid-startup. Falls back to the old title+length
     *  key when VLC omits the URL. */
    fun mediaKey(s: VlcStatus): String =
        s.inputUrl.ifBlank { "${s.title} ${s.lengthSec}" }

    /** Title to show: for a phone-served playback VLC reports the helper's relay id and then the
     *  file's embedded tag - never the name the user gave the file. The remembered hand-off name
     *  reads truer. PC-local playbacks keep VLC's title, and so does a stream proven to belong
     *  to another app: this app's remembered name must never label someone else's movie. */
    fun displayTitle(s: VlcStatus): String =
        when {
            s.relayOwned == true -> s.ownedRelayTitle ?: s.title
            // Legacy helpers provide no owner or item-scoped name. Do not reuse an unrelated saved name.
            else -> s.title
        }
}

/** "1:14:02" or "14:02". */
fun formatTime(totalSeconds: Long): String {
    val s = totalSeconds.coerceAtLeast(0)
    val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

/** Skip button labels: "5s" under a minute, "1m" at whole minutes. */
fun formatSkip(seconds: Int): String =
    if (seconds < 60) "${seconds}s" else "${seconds / 60}m"

val MAIN_SKIP_OPTIONS = listOf(5, 10, 15, 30)
val SECONDARY_SKIP_OPTIONS = listOf(15, 30, 60, 120, 180)

/** "1.6 GB" / "340 MB". */
fun formatSize(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes.toDouble() / (1L shl 30))
    bytes >= 1L shl 20 -> "%.0f MB".format(bytes.toDouble() / (1L shl 20))
    else -> "%.0f KB".format(bytes.toDouble() / 1024)
}

val VIDEO_EXTENSIONS = setOf("mkv", "mp4", "m4v", "avi", "wmv", "mov", "ts", "mpg", "mpeg", "webm", "flv", "vob")

fun isVideoFile(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in VIDEO_EXTENSIONS

/** Name for display: movies read cleaner without the ".mkv"/".mp4" tail. Display only - playback still uses the real name. */
fun displayName(name: String): String {
    if (!isVideoFile(name)) return name
    val stripped = name.substringBeforeLast('.')
    return stripped.ifBlank { name }
}
