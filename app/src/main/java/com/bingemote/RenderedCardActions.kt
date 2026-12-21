package com.bingemote

/** An issued row may remain in SystemUI if Android silently sheds a newer update.
 * All retained tokens still need the service's item/generation/freshness check. */
internal class RenderedCardActions<T> {
    private val active = LinkedHashMap<String, T>()
    fun prepare(value: T?): String? = if (value == null) null else java.util.UUID.randomUUID().toString()
    fun commit(token: String?, value: T?) {
        active.clear()
        retain(token, value)
    }
    fun retain(token: String?, value: T?) {
        if (token != null && value != null) active[token] = value
    }
    fun snapshot(): Map<String, T> = active.toMap()
    fun removeWhere(ineligible: (T) -> Boolean) { active.entries.removeAll { ineligible(it.value) } }
    fun resolve(token: String?): T? = active[token]
}
