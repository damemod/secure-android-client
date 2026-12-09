package com.ygsandbox.secureclient.domain.store

import com.ygsandbox.secureclient.domain.model.PackIdentity

/**
 * Local UI preferences for card grid density and explicit source selection. It is intentionally separate from
 * [com.ygsandbox.secureclient.domain.model.Settings]: layout is a presentation
 * concern, never part of the network configuration the native core validates.
 * Local storage only — no network, no JNI, no host grant.
 */
interface LayoutPrefsStore {
    /** One of "compact", "cozy", "roomy". Unknown values fall back to "cozy". */
    fun density(): String

    fun setDensity(value: String)

    fun selectedSource(): PackIdentity?

    fun setSelectedSource(source: PackIdentity)
}
