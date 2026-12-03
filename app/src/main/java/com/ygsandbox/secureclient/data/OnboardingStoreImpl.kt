package com.ygsandbox.secureclient.data

import android.content.Context
import com.ygsandbox.secureclient.domain.store.OnboardingStore

/** First-run flag in app-private SharedPreferences; no network or JNI. */
class OnboardingStoreImpl(context: Context) : OnboardingStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    override fun completed(): Boolean = prefs.getBoolean(KEY_DONE, false)
    override fun markCompleted() { prefs.edit().putBoolean(KEY_DONE, true).apply() }
    private companion object {
        const val PREFS_NAME = "onboarding"
        const val KEY_DONE = "done"
    }
}
