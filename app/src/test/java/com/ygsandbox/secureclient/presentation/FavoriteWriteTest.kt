package com.ygsandbox.secureclient.presentation

import com.ygsandbox.secureclient.domain.model.Favorites
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class FavoriteWriteTest {
    @Test fun publishedButUnconfirmedSaveReadsBackWithoutReplaying() {
        var disk = Favorites(emptySet(), emptyList())
        val updated = Favorites(setOf("item"), emptyList())
        var writes = 0
        val result = reconcileFavoriteWrite({
            writes++
            disk = updated
            throw IOException("directory sync")
        }, { disk })
        assertEquals(1, writes)
        assertEquals(updated, result.visible)
        assertFalse(result.confirmed)
    }

    @Test fun unreadableStateDoesNotReplaceTheLibraryWithAnEmptySet() {
        val result = reconcileFavoriteWrite({ throw IOException() }, { throw IOException() })
        assertNull(result.visible)
        assertFalse(result.confirmed)
    }
}
