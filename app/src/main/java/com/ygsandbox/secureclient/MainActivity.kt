package com.ygsandbox.secureclient

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ygsandbox.secureclient.data.ClientRepositoryImpl
import com.ygsandbox.secureclient.data.DocumentCacheStoreImpl
import com.ygsandbox.secureclient.data.OnboardingStoreImpl
import com.ygsandbox.secureclient.data.SharedPrefLayoutPrefsStore
import com.ygsandbox.secureclient.data.SharedPrefFavoriteStatusStore
import com.ygsandbox.secureclient.data.SharedPrefSearchHistoryStore
import com.ygsandbox.secureclient.presentation.AppScreen
import com.ygsandbox.secureclient.presentation.AppViewModel
import com.ygsandbox.secureclient.presentation.theme.AppTheme

class MainActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.ygsandbox.secureclient.core.LocaleHelper.apply(newBase))
    }

    private val viewModel: AppViewModel by viewModels {
        object : androidx.lifecycle.ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                val root = filesDir.absolutePath
                return AppViewModel(
                    repo = ClientRepositoryImpl(root, docCache = DocumentCacheStoreImpl(this@MainActivity)),
                    favoriteStatusStore = SharedPrefFavoriteStatusStore(this@MainActivity),
                    onboardingStore = OnboardingStoreImpl(this@MainActivity),
                    layoutPrefsStore = SharedPrefLayoutPrefsStore(this@MainActivity),
                    searchHistoryStore = SharedPrefSearchHistoryStore(this@MainActivity),
                ) as T
            }
        }
    }

    private val pickPluginFile = registerForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        // Read the selected text in the Activity (bound to its lifecycle) and
        // hand it back to the ViewModel; the manifest is still parsed and
        // validated entirely inside the native core.
        runCatching {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.onSuccess { text ->
            if (text != null) viewModel.onPluginFilePicked(text)
            else viewModel.onImportFileError()
        }.onFailure {
            viewModel.onImportFileError()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val state by viewModel.state.collectAsStateWithLifecycle()
            var language by remember { mutableStateOf(com.ygsandbox.secureclient.core.LocaleHelper.saved(this)) }
            AppTheme(
                themeMode = state.settings.themeMode,
                palette = state.settings.palette,
                eyeComfort = state.settings.eyeComfort,
            ) {
                AppScreen(
                    state = state,
                    vm = viewModel,
                    onPickPluginFile = { pickPluginFile.launch("*/*") },
                    currentLanguage = language,
                    onLanguageChanged = { value ->
                        com.ygsandbox.secureclient.core.LocaleHelper.save(this, value)
                        language = value
                        recreate()
                    },
                )
            }
        }
    }
}
