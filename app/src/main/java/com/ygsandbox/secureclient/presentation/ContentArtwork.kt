package com.ygsandbox.secureclient.presentation

import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal enum class ArtworkTreatment { Text, Atmosphere, Cover }

internal fun artworkTreatment(width: Int, height: Int): ArtworkTreatment {
    if (width <= 0 || height <= 0) return ArtworkTreatment.Text
    val ratio = width.toDouble() / height
    return if (minOf(width, height) < 100 || ratio < 0.45 || ratio > 3.0) {
        ArtworkTreatment.Atmosphere
    } else {
        ArtworkTreatment.Cover
    }
}

/** Only inspect files already resolved through the app's authorized thumbnail path. */
@Composable
internal fun artworkTreatment(file: File?): State<ArtworkTreatment> {
    return key(file) {
        produceState(ArtworkTreatment.Text) {
            if (file != null) value = withContext(Dispatchers.IO) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                runCatching { BitmapFactory.decodeFile(file.path, bounds) }
                    .fold({ artworkTreatment(bounds.outWidth, bounds.outHeight) }, { ArtworkTreatment.Text })
            }
        }
    }
}
