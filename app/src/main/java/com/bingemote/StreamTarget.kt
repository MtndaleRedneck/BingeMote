package com.bingemote

/** Captured target and shared handoff boundary. Product routes choose how and when to register. */
object StreamTarget {
    internal interface Route {
        val identity: Any
        fun state(): String?
        fun play(target: Target, url: String, subs: List<String>, name: String?, beforeSend: () -> Unit): String?
    }

    class Target internal constructor(private val route: Route, internal val isPlayer: Boolean = false) {
        override fun equals(other: Any?): Boolean = other is Target && isPlayer == other.isPlayer && route.identity == other.route.identity
        override fun hashCode(): Int = 31 * isPlayer.hashCode() + route.identity.hashCode()
        internal fun state() = route.state()
        internal fun dispatch(url: String, subs: List<String>, name: String?, beforeSend: () -> Unit) =
            route.play(this, url, subs, name, beforeSend)
    }

    fun capture(store: Store): Target? = captureProductStreamTarget(store)

    fun play(target: Target, url: String, subs: List<String>, name: String? = null, beforeSend: () -> Unit = {}) =
        target.dispatch(url, subs, name, beforeSend)

    internal fun playVlc(receiver: VlcStreamReceiver, url: String, subs: List<String>, name: String?,
                         beforeSend: () -> Unit, register: () -> Unit): String? {
        return receiver.play(url, subs, name) {
            // The local pairing gate passed. Register before the request can reach the PC.
            beforeSend()
            register()
        }
    }
}
