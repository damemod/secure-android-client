package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.usecase.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun RegistryRecoveryNotice(registry: SourceRegistry) {
    val warning by registry.recoveryWriteWarning.collectAsStateWithLifecycle()
    if (warning) Text(stringResource(R.string.registry_recovery_readback_warning))
}

@Composable
internal fun RegistryIdentityMigrationNotice(registry: SourceRegistry, summary: SourceIdentitySummary) {
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column {
        Text(stringResource(R.string.registry_identity_readable_count, summary.count))
        summary.names.forEach { name ->
            Text(name, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
        Text(stringResource(R.string.registry_identity_write_warning))
        OutlinedButton(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { registry.load() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The registry publishes the latest failure state.
                } finally {
                    busy = false
                }
            }
        }) { Text(stringResource(R.string.registry_retry_identity_write)) }
    }
}

@Composable
internal fun RegistryRecoveryPanel(registry: SourceRegistry) {
    var preview by remember { mutableStateOf<RecoveryPreview?>(null) }
    var selected by remember { mutableStateOf(emptySet<Int>()) }
    var edits by remember { mutableStateOf(emptyMap<Int,String>()) }
    var failed by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true; preview = null }
            finally { busy = false }
        }
    }
    Column {
        OutlinedButton(enabled = !busy, onClick = {
            perform {
                selected = emptySet()
                edits = emptyMap()
                preview = withContext(Dispatchers.IO) { registry.previewRecovery() }
            }
        }) { Text(stringResource(R.string.registry_preview)) }
        if (failed) Text(stringResource(R.string.registry_recovery_error))
    }
    preview?.let { data ->
        AlertDialog(
            onDismissRequest = { if (!busy) preview = null },
            title = { Text(stringResource(R.string.registry_preview)) },
            text = {
                LazyColumn(Modifier.heightIn(max = 400.dp)) {
                    item { Text(stringResource(R.string.registry_recovery_note)) }
                    itemsIndexed(data.rows) { index, row ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = index in selected, enabled = !busy && (row.status == "review" || row.status == "remove_invalid_badge" || row.status == "remove_invalid_poster" || row.status == "replace_invalid_author"),
                                onCheckedChange = { checked -> selected = if (checked) selected + index else selected - index })
                            Column {
                                if (row.status == "replace_invalid_author" && index in selected) {
                                    OutlinedTextField(value = edits[index].orEmpty(), enabled = !busy,
                                        onValueChange = { if (it.length <= 160) edits = edits + (index to it) },
                                        label = { Text(stringResource(R.string.registry_author_selector)) }, singleLine = true)
                                }
                                Text(stringResource(R.string.registry_row, index + 1, row.label))
                                if (row.status != "review") Text(stringResource(when (row.status) {
                                    "remove_invalid_badge" -> R.string.registry_remove_invalid_badge
                                    "remove_invalid_poster" -> R.string.registry_remove_invalid_poster
                                    "replace_invalid_author" -> R.string.registry_replace_invalid_author
                                    "conflict" -> R.string.registry_conflict
                                    "identity_uncertain", "unrecognized" -> R.string.registry_uncertain
                                    else -> R.string.registry_incompatible
                                }), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = selected.isNotEmpty() && !busy && selected.none { data.rows[it].status == "replace_invalid_author" && edits[it].isNullOrBlank() }, onClick = {
                    val indices = selected.sorted()
                    val selection = RecoverySelection(data.snapshot, indices, indices.filter { data.rows[it].status == "remove_invalid_badge" },
                        indices.filter { data.rows[it].status == "replace_invalid_author" }.map { AuthorEdit(it, edits.getValue(it)) },
                        indices.filter { data.rows[it].status == "remove_invalid_poster" })
                    perform {
                        withContext(Dispatchers.IO) { registry.restoreSelection(selection) }
                        preview = null
                    }
                }) { Text(stringResource(R.string.registry_restore, selected.size)) }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { preview = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}
