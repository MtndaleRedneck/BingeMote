package com.bingemote.stream

import android.os.Bundle
import androidx.test.runner.AndroidJUnitRunner

/** Only selected by the private debug build property. The regular release and debug runners are unchanged. */
class HostedShadeWriterOnlyRunner : AndroidJUnitRunner() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(Bundle(arguments ?: Bundle()).apply {
            putString("class", "com.bingemote.stream.HostedShadeWriterLifecycleTest")
        })
    }
}
