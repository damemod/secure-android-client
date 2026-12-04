package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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

@OptIn(ExperimentalMaterial3Api::class)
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
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.content_blocking), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.content_blocking_hint), style = MaterialTheme.typography.bodyMedium)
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
            if (terms.isNotEmpty()) {
                Text(stringResource(R.string.blocked_keywords_title), style = MaterialTheme.typography.titleSmall)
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
        TextButton(
            onClick = onDismiss,
            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
        ) { Text(stringResource(R.string.browse_filters_done)) }
    }
}
