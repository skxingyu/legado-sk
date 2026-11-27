package io.legado.app.ui.main.bookshelf

import org.junit.Assert.assertEquals
import org.junit.Test

class BookshelfProgressTest {

    @Test
    fun neverReadHasNoProgress() {
        assertEquals(0f, bookshelfReadingProgress(0, 0, 100), 0f)
        assertEquals(0f, bookshelfReadingProgress(-1, 5, 100), 0f)
        assertEquals(0f, bookshelfReadingProgress(3, 5, 0), 0f)
    }

    @Test
    fun countedFromFirstChapter() {
        assertEquals(0.01f, bookshelfReadingProgress(0, 20, 100), 1e-6f)
        assertEquals(0.5f, bookshelfReadingProgress(49, 0, 100), 1e-6f)
    }

    @Test
    fun clampsToFull() {
        assertEquals(1f, bookshelfReadingProgress(100, 0, 100), 0f)
        assertEquals(1f, bookshelfReadingProgress(999, 0, 10), 0f)
    }
}
