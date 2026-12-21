package com.bingemote

/** VLC watchdog identity includes the whole authenticated helper record, not VLC settings. */
internal class VlcStreamReceiver(private val held: PairedCredential, private val phonePin: () -> String = MediaControlsStream::identityPin) {
    private val identity = held.encode()
    override fun equals(other: Any?): Boolean = other is VlcStreamReceiver && identity == other.identity
    override fun hashCode(): Int = identity.hashCode()

    fun state(): String? = HelperClient.streamReceiverState(held)

    fun play(url: String, subs: List<String>, name: String?, beforeSend: () -> Unit): String? {
        return HelperClient.playStreamBound(held, url, phonePin(), subs, name, beforeSend)
    }
}
