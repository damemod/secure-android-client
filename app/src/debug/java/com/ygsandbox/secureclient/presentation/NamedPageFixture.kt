package com.ygsandbox.secureclient.presentation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class LocalPageFixturePlan(
    val format: String,
    val entry: String,
    val links: Map<String, Map<String, String>>,
) {
    fun toStack(): NamedPageStack {
        require(format == "local_page_plan1")
        return NamedPageStack(entry, links)
    }

    companion object {
        fun decode(json: String): LocalPageFixturePlan = Json.decodeFromString(json)
    }
}

/** In Interactive Preview, scroll, open source info from a row, then return. */
@Preview(name = "Compact", widthDp = 320, heightDp = 520, fontScale = 1.3f)
@Preview(name = "Wide", widthDp = 840, heightDp = 520)
@Composable
private fun NamedPageFixture() {
    val context = LocalContext.current
    val stack = remember(context) {
        context.assets.open("named-page-fixture.json").bufferedReader().use {
            LocalPageFixturePlan.decode(it.readText()).toStack()
        }
    }
    var visit by remember { mutableStateOf(stack.current) }

    MaterialTheme {
        Surface(Modifier.fillMaxSize()) {
            key(visit) {
                Column(Modifier.padding(16.dp)) {
                    if (visit.page == "my_shelf") {
                        val from = visit
                        val list = rememberLazyListState(visit.scroll.index, visit.scroll.offset)
                        Text("Sample catalog", style = MaterialTheme.typography.titleLarge)
                        LazyColumn(state = list) {
                            items(60, key = { it }) { i ->
                                TextButton(
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        val position = NamedPageStack.Scroll(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
                                        if (stack.open(from, "more", position)) visit = stack.current
                                    },
                                ) {
                                    Text("Item ${i + 1} · Open source info")
                                }
                            }
                        }
                    } else {
                        val from = visit
                        Text("About this sample source", style = MaterialTheme.typography.titleLarge)
                        Text("This local page uses no document or media request.")
                        TextButton(onClick = { if (stack.back(from)) visit = stack.current }) {
                            Text("Back to catalog")
                        }
                    }
                }
            }
        }
    }
}
