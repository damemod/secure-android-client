package com.ygsandbox.secureclient.domain.store

/**
 * Pure UI preference for card grid density. It is intentionally separate from
 * [com.ygsandbox.secureclient.domain.model.Settings]: layout is a presentation
 * concern, never part of the network configuration the native core validates.
 * Local storage only — no network, no JNI, no host grant.
 */
interface LayoutPrefsStore {
    /** One of "compact", "cozy", "roomy". Unknown values fall back to "cozy". */
    fun density(): String

    fun setDensity(value: String)
}
