package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.usecase.BlockedContent

@Composable
internal fun BlockedContentDialog(
    terms: List<String>,
    tags: List<String>,
    authors: List<String>,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
    onRemoveMetadata: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    val canAdd = remember(terms, draft) { BlockedContent.add(terms, draft) != terms }
    val add: () -> Unit = {
        if (canAdd) {
            onAdd(draft)
            draft = ""
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.content_blocking)) },
        text = {
            Column(
                Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.content_blocking_hint))
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it.take(BlockedContent.MAX_INPUT_LENGTH) },
                    label = { Text(stringResource(R.string.block_keyword)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { add() }),
                    supportingText = {
                        Text(stringResource(R.string.block_keywords_count, terms.size, BlockedContent.MAX_TERMS))
                    },
                )
                FilledTonalButton(onClick = add, enabled = canAdd) {
                    Text(stringResource(R.string.block_add))
                }
                terms.forEach { term ->
                    ListItem(
                        headlineContent = { Text(term) },
                        trailingContent = {
                            IconButton(onClick = { onRemove(term) }) {
                                Icon(Icons.Filled.Close, stringResource(R.string.block_remove, term))
                            }
                        },
                    )
                }
                listOf("tag" to tags, "author" to authors).forEach { (kind, values) ->
                    if (values.isNotEmpty()) {
                        Text(stringResource(if (kind == "tag") R.string.blocked_tags else R.string.blocked_authors))
                        values.forEach { value ->
                            ListItem(
                                headlineContent = { Text(value) },
                                trailingContent = {
                                    IconButton(onClick = { onRemoveMetadata(kind, value) }) {
                                        Icon(Icons.Filled.Close, stringResource(R.string.block_remove, value))
                                    }
                                },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.browse_filters_done)) } },
    )
}
