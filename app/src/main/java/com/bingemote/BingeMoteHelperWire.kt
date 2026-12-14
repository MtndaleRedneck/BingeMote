package com.bingemote

/** This product's helper identity. The shared client never borrows the sibling's wire identity. */
internal object HelperWire {
    const val PRODUCT = "BingeMote"
    const val DEFAULT_PORT = 8490
    const val DISCOVERY_PORT = 8489
    const val REPLY_MAGIC = "BINGEMOTE_HERE_V1"
    const val TOKEN_HEADER = "X-BingeMote-Token"
    const val IO_THREAD = "bingemote-io"
    const val MISSING_ROUTE = "BingeMote PC is too old for this app."
    const val NO_PC = "Can't reach $PRODUCT on the PC. Check that the PC is on and $PRODUCT is open."
}
