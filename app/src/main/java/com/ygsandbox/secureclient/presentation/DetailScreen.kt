package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.Card
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.MetadataKind
import com.ygsandbox.secureclient.domain.model.MetadataLookup
import com.ygsandbox.secureclient.domain.model.DetailField
import com.ygsandbox.secureclient.domain.model.DetailLayoutNode
import com.ygsandbox.secureclient.domain.model.DetailMetadataSlotPatch
import com.ygsandbox.secureclient.domain.model.Subscription
import com.ygsandbox.secureclient.domain.model.InstalledPlugin
import com.ygsandbox.secureclient.domain.usecase.Subscriptions
import com.ygsandbox.secureclient.domain.usecase.BlockedContent
import com.ygsandbox.secureclient.presentation.components.TactileButton
import com.ygsandbox.secureclient.presentation.components.TactileIconButton
import com.ygsandbox.secureclient.presentation.components.TactileTonalButton
import java.io.File

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun DetailScreen(
    detail: Detail,
    catalogPageTitle: String? = null,
    detailFields: List<DetailField>? = null,
    detailLayout: DetailLayoutNode? = null,
    detailMetadataSlot: DetailMetadataSlotPatch? = null,
    detailIdentity: String,
    sourceInstallationId: String,
    preferredQuality: Int,
    isFavorite: Boolean,
    isWatched: Boolean,
    loading: Boolean = false,
    failure: String? = null,
    onRetry: (() -> Unit)? = null,
    onFavorite: () -> Unit,
    onWatched: (Boolean) -> Unit,
    onPlay: (String, String) -> Unit,
    onDownload: (String, String, Int) -> Unit,
    metadataWorks: MetadataWorksActions?,
    onSubscribe: (String, String) -> Unit,
    onBlockMetadata: (String, String) -> Unit,
    onUnsubscribe: (Subscription) -> Unit,
    subscriptions: List<Subscription>,
    sourceId: String,
    source: InstalledPlugin?,
    blockedTags: List<String>,
    blockedAuthors: List<String>,
    structuredRecommendations: Boolean,
    recommendationRows: androidx.compose.foundation.lazy.LazyListScope.() -> Unit,
    episodePicker: @Composable () -> Unit,
    poster: (@Composable () -> File?)? = null,
) {
    if (loading || failure != null) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            catalogPageTitle?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
            Text(detail.title, style = MaterialTheme.typography.headlineMedium)
            if (loading) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(stringResource(R.string.loading))
            } else {
                Text(failure.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                if (onRetry != null) {
                    FilledTonalButton(onClick = onRetry) { Text(stringResource(R.string.detail_retry)) }
                }
            }
        }
        return
    }
    detail.articleBlocks?.let { blocks ->
        androidx.compose.runtime.key(sourceInstallationId, detailIdentity) {
            ArticleReader(detail.title, detail.author, blocks, isFavorite, onFavorite)
        }
        return
    }
    val customLayout = remember(detailMetadataSlot, detailLayout, detail) { detailSlotProjection(detailMetadataSlot, detailLayout, detail) }
    val customFields = if (detailMetadataSlot == null) detailPresentationFields(detailFields, detail) else null
    var selectedMetadata by remember(sourceInstallationId, detailIdentity, detail.id, detailMetadataSlot) { mutableStateOf<Pair<String, String>?>(null) }
    var discovery by remember(sourceInstallationId, detailIdentity, detail, detailMetadataSlot) { mutableStateOf<MetadataLookup?>(null) }
    val listState = androidx.compose.runtime.key(sourceInstallationId, detailIdentity) {
        androidx.compose.foundation.lazy.rememberLazyListState()
    }
    discovery?.let {
        if (metadataWorks != null) {
            MetadataWorks(it, metadataWorks) { discovery = null }
            return
        }
    }
    selectedMetadata?.let { (kind, value) ->
        val lookup = MetadataLookup(if (kind == "author") MetadataKind.Author else MetadataKind.Tag, value)
        val canSearchMetadata = metadataWorks?.supports?.invoke(lookup) == true
        val subscribed = Subscriptions.matching(subscriptions, sourceId, kind, value)
        val sourceCanSubscribe = source?.manifest?.id == sourceId && Subscriptions.supports(source)
        val maySubscribe = subscribed != null ||
            (sourceCanSubscribe && Subscriptions.canAdd(subscriptions, sourceId, kind, value))
        val blocked = if (kind == "tag") blockedTags else blockedAuthors
        val mayBlock = BlockedContent.addMetadata(blocked, value) != blocked
        ModalBottomSheet(onDismissRequest = { selectedMetadata = null }) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 24.dp, end = 24.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    stringResource(if (kind == "author") R.string.metadata_author_label else R.string.metadata_tag_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(value, style = MaterialTheme.typography.headlineSmall)
                Text(stringResource(R.string.metadata_action_hint), style = MaterialTheme.typography.bodyMedium)
                FilledTonalButton(
                    onClick = { selectedMetadata = null; discovery = lookup },
                    enabled = canSearchMetadata,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.metadata_works)) }
                if (!canSearchMetadata) {
                    Text(stringResource(R.string.subscription_source_unavailable), style = MaterialTheme.typography.bodySmall)
                }
                androidx.compose.material3.OutlinedButton(
                    onClick = {
                        selectedMetadata = null
                        if (subscribed == null) onSubscribe(kind, value) else onUnsubscribe(subscribed)
                    },
                    enabled = maySubscribe,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(if (subscribed == null) R.string.subscribe else R.string.subscription_remove)) }
                if (!maySubscribe) {
                    Text(stringResource(if (sourceCanSubscribe) R.string.subscription_limit_hint
                        else R.string.subscription_source_unavailable), style = MaterialTheme.typography.bodySmall)
                }
                TextButton(
                    onClick = { selectedMetadata = null; onBlockMetadata(kind, value) },
                    enabled = mayBlock,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.metadata_block), color = if (mayBlock) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
                if (!mayBlock) {
                    Text(stringResource(R.string.block_limit_hint), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    // Put the source closest to the user's preferred quality first, so the
    // first play button honors the setting; ties keep the original order.
    val sources = remember(detail.sources, preferredQuality) {
        detail.sources.withIndex().sortedBy { kotlin.math.abs(it.value.quality - preferredQuality) }
    }
    LazyColumn(Modifier.fillMaxSize(), state = listState) {
        catalogPageTitle?.let { title ->
            item { Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
        }
        item {
            DetailHero(detail.title, poster?.invoke())
        }
        sources.firstOrNull()?.value?.let { preferred ->
            item {
                TactileButton(
                    onClick = { onPlay(preferred.url, detail.title) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).heightIn(min = 52.dp),
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.player_play))
                }
            }
        }
        val projectedLayout = customLayout?.root
        if (projectedLayout != null) {
            item {
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
                    DetailLayoutView(projectedLayout, detail) { kind, value -> selectedMetadata = kind to value }
                }
            }
        } else if (customLayout == null && customFields != null) {
            item {
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    customFields.forEach { field ->
                        when (field) {
                            DetailField.Description -> Text(detail.description, style = MaterialTheme.typography.bodyMedium)
                            DetailField.Author -> AssistChip(
                                onClick = { selectedMetadata = "author" to detail.author },
                                label = { Text(stringResource(R.string.metadata_author_value, detail.author)) },
                            )
                            DetailField.Tags -> FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                detail.tags.forEach { tag ->
                                    AssistChip(onClick = { selectedMetadata = "tag" to tag }, label = { Text(tag) })
                                }
                            }
                        }
                    }
                }
            }
        }
        item {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                if (customLayout == null && customFields == null && detail.description.isNotBlank()) {
                    Text(detail.description, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 12.dp))
                }
                if (customLayout == null && customFields == null && (detail.author.isNotBlank() || detail.tags.isNotEmpty())) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(bottom = 12.dp),
                    ) {
                        if (detail.author.isNotBlank()) {
                            AssistChip(
                                onClick = { selectedMetadata = "author" to detail.author },
                                label = { Text(stringResource(R.string.metadata_author_value, detail.author)) },
                            )
                        }
                        detail.tags.forEach { tag ->
                            AssistChip(
                                onClick = { selectedMetadata = "tag" to tag },
                                label = { Text(tag) },
                            )
                        }
                    }
                }
            }
        }
        item { episodePicker() }
        item {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TactileButton(onClick = onFavorite) {
                        Icon(
                            imageVector = if (isFavorite) Icons.Filled.Favorite
                            else Icons.Filled.FavoriteBorder,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(if (isFavorite) stringResource(R.string.saved) else stringResource(R.string.save))
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                    ) {
                        Row(
                            Modifier.toggleable(value = isWatched, role = androidx.compose.ui.semantics.Role.Switch, onValueChange = onWatched)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Switch(checked = isWatched, onCheckedChange = null)
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.watched), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
        item {
            Text(
                stringResource(R.string.nav_sources),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
            )
        }
        items(sources, key = { "detail-source:${it.index}" }) { (_, source) ->
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                shape = RoundedCornerShape(12.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TactileTonalButton(
                        onClick = { onPlay(source.url, detail.title) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.source_quality, source.label, source.quality))
                    }
                    Spacer(Modifier.width(8.dp))
                    TactileIconButton(
                        onClick = { onDownload(source.url, detail.title, source.quality) },
                        contentDescription = stringResource(R.string.download),
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null)
                    }
                }
            }
        }
        if (structuredRecommendations) recommendationRows() else {
        item {
            Text(
                stringResource(R.string.related),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(start = 16.dp, top = 20.dp, bottom = 4.dp),
            )
        }
        if (detail.related.isEmpty()) {
            item {
                Text(
                    stringResource(R.string.related_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        } else {
            item {
                Text(stringResource(R.string.related_title_only), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }
        }
        // Legacy titles have no verified target. Do not infer one by searching.
        items(detail.related) { card ->
            ListItem(headlineContent = { Text(card.title) })
        }
        }
    }
}

@Composable
private fun DetailHero(title: String, file: File?) {
    val treatment by artworkTreatment(file)
    val context = LocalContext.current
    val request = remember(context, file, treatment) {
        file?.takeIf { treatment != ArtworkTreatment.Text }?.let {
            val size = if (treatment == ArtworkTreatment.Atmosphere) 192 else 960
            ImageRequest.Builder(context).data(it).size(size, size).build()
        }
    }
    val painter = key(request) { rememberAsyncImagePainter(request) }
    val imageState by painter.state.collectAsState()
    val hasImage = request != null && imageState is AsyncImagePainter.State.Success
    val surface = MaterialTheme.colorScheme.surface
    val accent = if ((title.hashCode() and 1) == 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary
    Box(
        Modifier.fillMaxWidth().heightIn(min = if (hasImage && treatment == ArtworkTreatment.Cover) 228.dp else 164.dp)
            .clipToBounds()
            .background(Brush.linearGradient(listOf(lerp(surface, accent, 0.22f), surface))),
    ) {
        if (hasImage) {
            val ambient = treatment == ArtworkTreatment.Atmosphere
            androidx.compose.foundation.Image(
                painter, null,
                Modifier.matchParentSize().then(if (ambient) Modifier.blur(36.dp) else Modifier),
                alpha = if (ambient) 0.34f else 1f,
                contentScale = ContentScale.Crop,
            )
            if (!ambient) Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                listOf(surface.copy(alpha = 0.16f), surface.copy(alpha = 0.97f)),
            )))
        }
        if (!hasImage || treatment != ArtworkTreatment.Cover) {
            val first = title.trim().takeIf { it.isNotEmpty() }?.let { it.substring(0, Character.charCount(it.codePointAt(0))) }
            if (first != null) Text(
                first, Modifier.align(Alignment.TopEnd).padding(end = 18.dp).clearAndSetSemantics {},
                style = MaterialTheme.typography.displayLarge.copy(fontSize = 112.sp),
                color = accent.copy(alpha = 0.16f),
            )
        }
        Text(
            title, Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 24.dp, bottom = 18.dp),
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
