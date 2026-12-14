package com.bingemote

internal fun playbackHeadline(refused: Boolean, lost: Boolean, vlcClosed: Boolean, title: String?): String = when {
    refused -> "VLC refused the password"
    lost -> "Trying to reconnect"
    vlcClosed -> "VLC isn't open"
    else -> title?.let { displayName(it).ifBlank { "Nothing playing" } } ?: "Nothing playing"
}

internal fun playbackCaption(lost: Boolean, vlcClosed: Boolean, state: String?): String = when {
    lost -> "Both devices need to be on the same network"
    vlcClosed -> "Pick a film in Movies and it starts by itself"
    state == "playing" -> "Playing"
    state == "paused" -> "Paused"
    else -> "Stopped"
}
