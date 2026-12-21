package com.bingemote

/**
 * BingeMote's half of the shared fixture teardown/seed adapter. The shared androidTest
 * fixtures (MoviesStaleLoadTest, NotificationFeedbackTest) are byte-identical across
 * BingeMote and Zephyr; every app-specific behavior they need routes through this
 * object so the shared files never carry app branches. Policy class diverged:
 * the two apps' adapters differ BY DESIGN.
 */
object FixtureTeardown {
    /** Back to no Secure helper pairing and no fixture prefs: forget the credential,
     *  then drop the secure-pairing shadow prefs so nothing from one fixture leaks
     *  into the next. (The VLC fixtures pair through the real secure save path;
     *  pairing residue is process- and disk-wide, so forget through the production path too.) */
    fun cleanup(ctx: android.content.Context) {
        MediaControlsService.testVisibleDiscovery = false
        ctx.getSharedPreferences(SHADE_PREFS, android.content.Context.MODE_PRIVATE).edit().clear().commit()
        PlaybackCardDismissal.resetDeliveryFixture()
        SecurePairSave.forget(Store(ctx).securePairStore)
        ctx.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("secrets", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    }

    /** Playback fixtures need both the pairing and residual preferences reset before starting. */
    fun resetPlayback(ctx: android.content.Context) = cleanup(ctx)

    const val pcHelperTokenHeader = "X-BingeMote-Token"
    const val pcHelperName = "BingeMote"
    val settingsTopText = "Your PC"
    fun seedDeadHelper(store: Store, port: Int) {
        store.helperToken = "modernization-fixture"
        store.helperPort = port
    }
    @Suppress("UNUSED_PARAMETER")
    fun settingsScrollDiagnostics(text: String) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun setupPairedPcFixture(intent: android.content.Intent) = Unit
    /** BingeMote's configured gate for the plain seed: a stored VLC password and the
     *  legacy plain-token helper state (BM's VLC path needs no Secure pairing). */
    fun seedConfigured(ctx: android.content.Context) {
        Store(ctx).vlcPassword = "x"
        Store(ctx).helperToken = ""
    }

    /** BingeMote's only source is VLC: the shared seed adds nothing here. */
    fun seedSourcePrefs(editor: android.content.SharedPreferences.Editor): android.content.SharedPreferences.Editor = editor
}
