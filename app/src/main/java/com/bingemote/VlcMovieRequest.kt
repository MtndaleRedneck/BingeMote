package com.bingemote

internal object VlcMovieRequest {
    data class Target(val record: PairedCredential, val port: Int, val password: String)

    sealed interface Outcome {
        data object Woke : Outcome
        data object Started : Outcome
        data class Resume(val position: Long, val length: Long) : Outcome
    }

    fun play(target: Target, path: String, resume: Boolean?): Outcome {
        val record = target.record
        val response = HelperClient.playMovie(record.host, record.port, record.token, path, target.port,
            target.password, fullscreen = true, resume = resume, expectedRecord = record)
        if (response.optBoolean("woke", false)) return Outcome.Woke
        val ask = response.optJSONObject("ask") ?: return Outcome.Started
        return Outcome.Resume(ask.optLong("position", 0), ask.optLong("length", 0))
    }
}

/** Only phone-safe helper failures reach the movie screen. */
internal fun moviePlayFailure(e: Exception): String = when (e) {
    is HelperClient.BadToken, is HelperClient.Unreachable, is HelperClient.ConnectTimeout -> e.message
    else -> null
} ?: "The PC could not start the movie."
