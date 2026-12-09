package com.ygsandbox.secureclient.presentation

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ygsandbox.secureclient.R
import com.ygsandbox.secureclient.domain.model.LocalPages

internal fun AppState.localHomePages(): LocalPages? =
    activePlugin?.takeIf { tab == Tab.Home && it.canOpenAsSource() && it.bindingIdentity() != null }
        ?.manifest?.site?.localPages?.takeIf { it.version == 1 }

internal fun LocalPages.createNavigationStack(): NamedPageStack = NamedPageStack(
    entry,
    pages.associate { page -> page.id to page.links.associate { it.id to it.target } },
)

@Composable
internal fun LocalPageNavigator(
    plan: LocalPages,
    sourceCurrent: () -> Boolean,
    retainedStack: NamedPageStack? = null,
    catalog: @Composable ((@Composable () -> Unit)?) -> Unit,
) {
    val pages = remember(plan) { plan.pages.associateBy { it.id } }
    val stack = retainedStack ?: remember(plan) { plan.createNavigationStack() }
    var visit by remember(stack) { mutableStateOf(stack.current) }
    val catalogState = rememberSaveableStateHolder()
    fun back() {
        if (stack.back(visit)) visit = stack.current
    }
    val canGoBack = stack.canGoBack
    BackHandler(enabled = canGoBack, onBack = ::back)
    val page = pages.getValue(visit.page)
    val from = visit
    val links: (@Composable () -> Unit)? = if (page.links.isEmpty() && !(visit.page == plan.entry && canGoBack)) null else ({
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(horizontal = 4.dp)) {
            if (visit.page == plan.entry && canGoBack) {
                item { TextButton(onClick = ::back) { Text(stringResource(R.string.back)) } }
            }
            items(page.links, key = { it.id }) { link ->
                AssistChip(onClick = {
                    if (sourceCurrent() && stack.open(from, link.id, NamedPageStack.Scroll())) visit = stack.current
                }, label = { Text(link.label) })
            }
        }
    })

    if (visit.page == plan.entry) {
        catalogState.SaveableStateProvider(plan.entry) { catalog(links) }
    } else {
        key(visit) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = ::back) { Text(stringResource(R.string.back)) }
                Text(page.title, style = MaterialTheme.typography.headlineSmall)
                Text(page.body.orEmpty())
                links?.invoke()
            }
        }
    }
}
