package com.bingemote

import androidx.compose.foundation.ScrollState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Reset on fresh entry if requested; preserve the existing position on Back. */
internal fun navigateWithScroll(scope: CoroutineScope, reset: ScrollState?, open: () -> Unit) {
    scope.launch {
        reset?.scrollTo(0)
        open()
    }
}
