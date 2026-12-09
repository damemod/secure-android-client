package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.ArticleBlock
import com.ygsandbox.secureclient.domain.model.ArticleBlockKind

/** Every block is plain text. Rendering does not resolve links or start loads. */
@Composable
internal fun ArticleReader(
    title: String,
    author: String,
    blocks: List<ArticleBlock>,
    isFavorite: Boolean,
    onFavorite: () -> Unit,
) {
    val readableWidth = Modifier.widthIn(max = 680.dp).fillMaxWidth()
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        item(key = "title") {
            Text(title, modifier = readableWidth.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)
        }
        if (author.isNotBlank()) item(key = "author") {
            Text(author, modifier = readableWidth, style = MaterialTheme.typography.labelLarge)
        }
        itemsIndexed(blocks, key = { index, _ -> "body:$index" }) { _, block ->
            val style = when (block.kind) {
                ArticleBlockKind.Heading -> MaterialTheme.typography.titleLarge
                ArticleBlockKind.Quote -> MaterialTheme.typography.bodyLarge.copy(fontStyle = FontStyle.Italic)
                ArticleBlockKind.Paragraph, ArticleBlockKind.ListItem -> MaterialTheme.typography.bodyLarge
            }
            val modifier = if (block.kind == ArticleBlockKind.Heading) readableWidth.semantics { heading() } else readableWidth
            Text(
                text = if (block.kind == ArticleBlockKind.ListItem) "• ${block.text}" else block.text,
                modifier = modifier,
                style = style,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        item(key = "save") {
            TextButton(onClick = onFavorite) {
                Text(stringResource(if (isFavorite) R.string.saved else R.string.save))
            }
        }
    }
}
