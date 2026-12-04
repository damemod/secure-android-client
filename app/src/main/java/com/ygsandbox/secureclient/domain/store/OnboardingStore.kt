package com.ygsandbox.secureclient.domain.store

/** Records whether the one-time welcome flow has been completed. */
interface OnboardingStore {
    fun completed(): Boolean
    fun markCompleted()
}
