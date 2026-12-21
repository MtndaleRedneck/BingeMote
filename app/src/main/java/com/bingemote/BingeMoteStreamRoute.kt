package com.bingemote

import com.bingemote.stream.StreamCoordinator

internal fun captureProductStreamTarget(store: Store): StreamTarget.Target? =
    (store.helperPairing() as? PairedCredential.State.Secure)?.credential?.let { bingemoteVlcTarget(it) }

internal fun bingemoteVlcTarget(record: PairedCredential, phonePin: () -> String = MediaControlsStream::identityPin): StreamTarget.Target {
    val receiver = VlcStreamReceiver(record, phonePin)
    return StreamTarget.Target(object : StreamTarget.Route {
        override val identity = receiver
        override fun state() = receiver.state()
        override fun play(target: StreamTarget.Target, url: String, subs: List<String>, name: String?, beforeSend: () -> Unit): String? {
            return StreamTarget.playVlc(receiver, url, subs, name, beforeSend) {
                StreamCoordinator.servedReceivers.add(target)
                StreamCoordinator.servedTarget = StreamCoordinator.ServedTarget.VLC
            }
        }
    })
}
