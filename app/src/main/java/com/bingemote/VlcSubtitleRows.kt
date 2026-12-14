package com.bingemote

internal data class VlcSubtitleRows(
    val offChecked: Boolean,
    val showDetail: Boolean = false,
    val files: List<Pair<HelperClient.SubtitleFile, Boolean>> = emptyList(),
    val tracks: List<Pair<SubTrack, Boolean>> = emptyList(),
    val showChecking: Boolean = false,
    val showEmptyNotice: Boolean = false,
    val error: String? = null,
) {
    val showFirstDivider get() = files.isNotEmpty() || tracks.isNotEmpty() || error != null || showEmptyNotice
    val showTrackDivider get() = files.isNotEmpty() && tracks.isNotEmpty()
}

internal fun vlcSubtitleRows(tracks: List<SubTrack>, folder: HelperClient.SubtitleFolder?,
    picked: Int?, pickedFile: String?, outcomeUnknown: Boolean, unreachable: Boolean, helperDown: Boolean,
    loading: Boolean, error: String?): VlcSubtitleRows {
    val off = !outcomeUnknown && pickedFile == null && (picked == -1 || (picked == null && tracks.none { it.selected }))
    if (unreachable || helperDown) return VlcSubtitleRows(off)
    val mapped = folder?.files?.flatMap { it.trackIds }?.toSet().orEmpty()
    return VlcSubtitleRows(
        offChecked = off,
        showDetail = true,
        files = folder?.files.orEmpty().map { file ->
            file to (!outcomeUnknown && (pickedFile == file.id || (pickedFile == null &&
                file.trackIds.any { id -> if (picked != null) picked == id else tracks.any { it.id == id && it.selected } })))
        },
        tracks = tracks.filter { it.id !in mapped }.map { track ->
            track to (!outcomeUnknown && pickedFile == null && (if (picked != null) picked == track.id else track.selected))
        },
        showChecking = loading && folder == null,
        showEmptyNotice = tracks.isEmpty() && folder != null && folder.files.isEmpty() && !loading && error == null,
        error = error,
    )
}
