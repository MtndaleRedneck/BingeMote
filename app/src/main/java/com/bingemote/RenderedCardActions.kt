package com.bingemote

/** The identifier is unique to one posted card (including across service restarts). It is
 * not a request id: repeated intentional taps of the same still-current seek button work. */
internal class RenderedCardActions<T> {
    private var active: Pair<String, T>? = null
    fun prepare(value: T?): String? = if (value == null) null else java.util.UUID.randomUUID().toString()
    fun commit(token: String?, value: T?) {
        active = if (token != null && value != null) token to value else null
    }
    fun resolve(token: String?): T? = active?.takeIf { it.first == token }?.second
}
