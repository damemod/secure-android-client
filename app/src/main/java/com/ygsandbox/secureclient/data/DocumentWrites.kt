package com.ygsandbox.secureclient.data

import com.ygsandbox.secureclient.domain.store.DocumentTicket

/** Used only under the document store lock. Forgotten tickets can never publish. */
internal class DocumentWrites {
    private val pending = LinkedHashMap<String, DocumentTicket>()
    fun begin(key: String) = begin(DocumentTicket(key))
    fun begin(ticket: DocumentTicket): DocumentTicket {
        val key = ticket.key
        pending.remove(key)
        pending[key] = ticket
        if (pending.size > 64) pending.remove(pending.keys.first())
        return ticket
    }
    fun current(ticket: DocumentTicket) = pending[ticket.key] === ticket
    fun finish(ticket: DocumentTicket) { if (current(ticket)) pending.remove(ticket.key) }
    fun clear() = pending.clear()

    companion object {
        fun fresh(written: Long, now: Long, seconds: Int?): Boolean {
            if (written <= 0) return false
            // Only a finite TTL compares the clock. An unbounded cache must
            // survive a device clock that moved back before the write time;
            // requiring now >= written would otherwise make offline pages
            // unopenable after a clock rollback. Keep rejecting an invalid
            // write stamp regardless of TTL.
            if (seconds != null && (now < written || now - written >= seconds * 1000L)) return false
            return true
        }
    }
}
