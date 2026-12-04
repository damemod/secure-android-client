package com.ygsandbox.secureclient.presentation

import android.content.Context

/**
 * A user-facing message carried across the ViewModel/UI boundary without
 * embedding a language in the domain or state-holder layer. The ViewModel
 * selects a resource id; [resolve] reads it with the activity's locale context
 * (set by LocaleHelper in attachBaseContext).
 *
 * Resolution is a plain function, not @Composable, so it can be called from
 * LaunchedEffect coroutines that show a snackbar.
 */
sealed interface UserMessage {
    data class Res(val resId: Int, val args: List<Any> = emptyList()) : UserMessage
}

fun UserMessage.resolve(context: Context): String = when (this) {
    is UserMessage.Res -> if (args.isEmpty()) {
        context.getString(resId)
    } else {
        context.getString(resId, *args.toTypedArray())
    }
}
