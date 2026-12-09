package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.ContentReference

internal fun LazyListScope.recommendationRows(
    scope: String, rows: List<ContentReference>, illustrated: Boolean, imagesAllowed: Boolean, enabled: Boolean,
    toggle: () -> Unit, image: suspend (String) -> String?, select: (String) -> Unit,
) {
    if (rows.isEmpty()) return
    item {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.related), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (imagesAllowed && rows.any { it.thumb.isNotEmpty() }) IconButton(onClick = toggle) {
                Icon(
                    if (illustrated) Icons.AutoMirrored.Filled.FormatListBulleted else Icons.Filled.Image,
                    contentDescription = stringResource(if (illustrated) R.string.related_mode_text else R.string.related_mode_images),
                    modifier = Modifier.size(26.dp),
                )
            }
        }
    }
    items(rows, key = { "recommendation:$scope:" + it.id }) { row ->
        val path = if (illustrated && imagesAllowed && row.thumb.isNotBlank()) {
            key(row.id, row.thumb) {
                val loaded by produceState<String?>(null) { value = image(row.id) }
                loaded
            }
        } else null
        val file = thumbnailFile(path)
        val treatment by artworkTreatment(file)
        val context = LocalContext.current
        val request = remember(context, file, treatment) {
            if (file != null && treatment == ArtworkTreatment.Cover) {
                ImageRequest.Builder(context).data(file).size(256, 144).build()
            } else null
        }
        val painter = key(request) { rememberAsyncImagePainter(request) }
        val imageState by painter.state.collectAsState()
        RecommendationRow(
            title = row.title,
            group = row.group,
            onClick = if (enabled) ({ select(row.id) }) else null,
            thumbnail = if (request != null && imageState is AsyncImagePainter.State.Success) ({
                Image(painter, null, Modifier.size(width = 96.dp, height = 54.dp), contentScale = ContentScale.Crop)
            }) else null,
        )
    }
}

@Composable
internal fun RecommendationRow(
    title: String,
    group: String = "",
    onClick: (() -> Unit)? = null,
    thumbnail: (@Composable () -> Unit)? = null,
) {
    ListItem(
        headlineContent = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = if (group.isNotBlank()) ({
            Text(group, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }) else null,
        leadingContent = thumbnail,
        modifier = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier,
    )
    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
}
