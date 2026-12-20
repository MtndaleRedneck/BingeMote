package com.bingemote

/** Bounded diagnostic trace enabled only by instrumentation. Serial and control states only. */
internal object ShadeFixtureTrace {
    private var rows: ArrayDeque<String>? = null
    @Synchronized fun start() { if (BuildConfig.DEBUG) rows = ArrayDeque() }
    @Synchronized fun stop() { rows = null }
    @Synchronized fun add(event: String) {
        val trace = rows ?: return
        if (trace.size >= 128) trace.removeFirst()
        trace.addLast("${android.os.SystemClock.elapsedRealtime()} $event")
    }
    @Synchronized fun snapshot(): List<String> = rows?.toList().orEmpty()
}
