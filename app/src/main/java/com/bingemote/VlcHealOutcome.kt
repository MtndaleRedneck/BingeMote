package com.bingemote

/** Shared interpretation after an adopt attempt. Storage and replay-slot formats stay product-owned. */
internal object VlcHealOutcome {
    fun grantWasSpent(status: Int?) = status == 410

    fun owns(originalRecord: String?, originalPassword: String, adoptedPassword: String?,
             currentRecord: String?, currentPassword: String?): Boolean =
        originalRecord != null && originalRecord == currentRecord &&
            currentPassword == (adoptedPassword ?: originalPassword)
}
