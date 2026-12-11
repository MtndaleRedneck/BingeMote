package com.bingemote

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Test-fixture mirror of the PC helper's /vlc/relay route (helper/BingeMoteHelper/VlcRelay.cs).
 * The phone's Vlc side now reaches VLC only through the paired helper over the pinned TLS
 * channel, so any fake that stands in for the PC must forward relay requests to the local
 * plaintext VLC stub the way the real helper does: GET /requests/<page>?<query> on loopback
 * with the PC's current VLC password as Basic auth, mirroring VLC's status code and raw body
 * back. Like the real Forward: VLC's own 401 is reported as 422 (so the phone can run its one
 * adopt-heal without mistaking it for a dead pairing token), any other non-success is 502, a
 * timeout is 504, and a connection failure is 502.
 */
internal object VlcRelayForward {
    fun forward(targetPort: Int, password: String?, requestBody: String): Pair<Int, String> {
        val page: String
        val query: String
        try {
            val j = JSONObject(requestBody)
            page = j.optString("page").ifBlank { "status.json" }
            query = j.optString("query")
        } catch (e: Exception) {
            return 400 to "{\"error\":\"bad relay request\"}"
        }
        // No live stub (or none started): the real helper answers 502 fast when VLC is down -
        // a hang here would let a poll outlive the test's connection-loss window.
        if (targetPort <= 0) return 502 to "{\"error\":\"vlc unreachable\"}"
        val url = "http://127.0.0.1:$targetPort/requests/$page" + (if (query.isEmpty()) "" else "?$query")
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 3000
                if (password != null) {
                    val basic = android.util.Base64.encodeToString(":$password".toByteArray(), android.util.Base64.NO_WRAP)
                    setRequestProperty("Authorization", "Basic $basic")
                }
            }
            val code = conn.responseCode
            if (code == 401) {
                422 to "{\"error\":\"vlc rejected the password\"}"
            } else {
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.readBytes()?.toString(Charsets.UTF_8) ?: ""
                if (code in 200..299) 200 to body else 502 to "{\"error\":\"vlc error\",\"code\":$code}"
            }
        } catch (e: java.net.SocketTimeoutException) {
            504 to "{\"error\":\"vlc timeout\"}"
        } catch (e: Exception) {
            502 to "{\"error\":\"vlc unreachable\"}"
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Streaming variant for the held-late-reply fixture: a real VLC (and the stub that stands
     * in for it) can start answering and then hold the body open, and the phone's relay read
     * timeout is PER READ, so the fake helper must pass those early bytes straight through
     * instead of buffering the whole body first. Writes the full HTTP response to [out]:
     * a 2xx goes out close-delimited (headers first, then each body chunk as it arrives, then
     * the caller closes the socket); errors keep the buffered Content-Length framing and the
     * same status mapping as [forward].
     */
    fun forwardStreaming(targetPort: Int, password: String?, requestBody: String, out: java.io.OutputStream) {
        val page: String
        val query: String
        try {
            val j = JSONObject(requestBody)
            page = j.optString("page").ifBlank { "status.json" }
            query = j.optString("query")
        } catch (e: Exception) {
            writeBuffered(out, 400, "{\"error\":\"bad relay request\"}")
            return
        }
        if (targetPort <= 0) {
            writeBuffered(out, 502, "{\"error\":\"vlc unreachable\"}")
            return
        }
        val url = "http://127.0.0.1:$targetPort/requests/$page" + (if (query.isEmpty()) "" else "?$query")
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 3000
                if (password != null) {
                    val basic = android.util.Base64.encodeToString(":$password".toByteArray(), android.util.Base64.NO_WRAP)
                    setRequestProperty("Authorization", "Basic $basic")
                }
            }
            val code = conn.responseCode
            if (code == 401) {
                writeBuffered(out, 422, "{\"error\":\"vlc rejected the password\"}")
            } else if (code in 200..299) {
                out.write("HTTP/1.1 200 X\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                val buf = ByteArray(256)
                conn.inputStream.use { s ->
                    while (true) {
                        val n = s.read(buf)
                        if (n < 0) break
                        if (n > 0) { out.write(buf, 0, n); out.flush() }
                    }
                }
            } else {
                writeBuffered(out, 502, "{\"error\":\"vlc error\",\"code\":$code}")
            }
        } catch (e: java.net.SocketTimeoutException) {
            writeBuffered(out, 504, "{\"error\":\"vlc timeout\"}")
        } catch (e: Exception) {
            writeBuffered(out, 502, "{\"error\":\"vlc unreachable\"}")
        } finally {
            conn?.disconnect()
        }
    }

    private fun writeBuffered(out: java.io.OutputStream, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        out.write("HTTP/1.1 $code X\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(bytes)
        out.flush()
    }
}
