package com.bingemote

/** VLC sometimes hands back mixed separators ("Desktop\/Movies"); store and show one clean form. Keeps a leading "\\" (network share) intact. */
internal fun normalizeWinPath(p: String): String =
    // Lambda replacement on purpose: a "\" string replacement is an invalid escape and throws on a match.
    p.trim().replace('/', '\\').replace(Regex("(?<=.)\\\\{2,}")) { "\\" }
