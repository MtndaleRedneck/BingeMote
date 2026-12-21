package com.bingemote

/** Read-only correlation IDs from the already authenticated playback response. No ID means legacy/unproven. */
internal object HostedPlaybackIds {
    private fun opaqueHex(value: String?, length: Int): String? = value?.takeIf {
        it.length == length && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' }
    }
    fun vlc(value: String?): String? = opaqueHex(value, 64)
    fun native(value: String?): String? = opaqueHex(value, 32)
}
