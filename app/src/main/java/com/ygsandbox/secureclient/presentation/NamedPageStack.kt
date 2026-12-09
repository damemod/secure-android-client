package com.ygsandbox.secureclient.presentation

/**
 * One window's local navigation. Construct from an already checked load-free
 * page plan for the active installation; discard it when the plan or source
 * changes. Expected to be used from the UI thread.
 */
internal class NamedPageStack(
    entry: String,
    links: Map<String, Map<String, String>>,
) {
    private val links = links.mapValues { it.value.toMap() }

    data class Scroll(val index: Int = 0, val offset: Int = 0) {
        init {
            require(index >= 0 && offset >= 0)
        }
    }

    // Identity represents one activation, not the page name or saved position.
    class Visit internal constructor(val page: String, val scroll: Scroll)

    private data class Frame(val page: String, val scroll: Scroll)
    private val history = ArrayDeque<Frame>()
    var current = Visit(entry, Scroll())
        private set
    val canGoBack: Boolean get() = history.isNotEmpty()

    fun open(from: Visit, control: String, scroll: Scroll): Boolean {
        if (from !== current || history.size >= MAX_BACK_ENTRIES) return false
        val next = links[from.page]?.get(control) ?: return false
        if (next == from.page || !links.containsKey(next)) return false
        history.addLast(Frame(from.page, scroll))
        current = Visit(next, Scroll())
        return true
    }

    fun back(from: Visit): Boolean {
        if (from !== current) return false
        val frame = history.removeLastOrNull() ?: return false
        current = Visit(frame.page, frame.scroll)
        return true
    }

    companion object {
        private const val MAX_BACK_ENTRIES = 8
    }
}
