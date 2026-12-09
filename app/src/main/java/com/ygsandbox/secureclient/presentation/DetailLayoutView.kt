package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.Detail
import com.ygsandbox.secureclient.domain.model.DetailField
import com.ygsandbox.secureclient.domain.model.DetailLayoutNode

/** Renderer receives only host-owned detail values and existing host callbacks. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DetailLayoutView(node: DetailLayoutNode, detail: Detail, onMetadata: (String, String) -> Unit) {
    when (node) {
        is DetailLayoutNode.Column -> Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            node.children.forEach { DetailLayoutView(it, detail, onMetadata) }
        }
        is DetailLayoutNode.Row -> BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth < 400.dp) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    node.children.forEach { DetailLayoutView(it, detail, onMetadata) }
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    node.children.forEach { child ->
                        Box(Modifier.weight(1f)) { DetailLayoutView(child, detail, onMetadata) }
                    }
                }
            }
        }
        is DetailLayoutNode.WhenPresent -> Unit // Consumed by the bounded projection.
        is DetailLayoutNode.Field -> when (node.field) {
            DetailField.Description -> Text(detail.description, style = MaterialTheme.typography.bodyMedium)
            DetailField.Author -> AssistChip(
                onClick = { onMetadata("author", detail.author) },
                label = { Text(stringResource(R.string.metadata_author_value, detail.author)) },
            )
            DetailField.Tags -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                detail.tags.forEach { tag -> AssistChip(onClick = { onMetadata("tag", tag) }, label = { Text(tag) }) }
            }
        }
    }
}
