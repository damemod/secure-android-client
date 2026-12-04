package com.ygsandbox.secureclient.core

/** Bounds prefetch and delivery independently of the transport's response size. */
internal class PlaybackReadWindow(
    start: Long,
    private val length: Long?,
    private val resourceLength: Long?,
) {
    var position: Long = start
        private set
    private var consumed = 0L

    fun openLength(): Long? = length ?: resourceLength?.let { it - position }

    fun limit(requested: Int): Int {
        val byRequest = length?.minus(consumed) ?: Long.MAX_VALUE
        val byResource = resourceLength?.minus(position) ?: Long.MAX_VALUE
        return minOf(requested.toLong(), byRequest, byResource, Long.MAX_VALUE - position).coerceAtLeast(0).toInt()
    }

    fun endFor(bytes: Int): Long = position + minOf(bytes.toLong() - 1, Long.MAX_VALUE - position)

    fun advance(bytes: Int) {
        position += bytes
        consumed += bytes
    }
}
