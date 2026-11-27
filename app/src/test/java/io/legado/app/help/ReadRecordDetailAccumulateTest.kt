package io.legado.app.help

import io.legado.app.data.entities.ReadRecordDetail
import org.junit.Assert.assertEquals
import org.junit.Test

class ReadRecordDetailAccumulateTest {

    @Test
    fun firstRecordOfTheDayStartsFromDelta() {
        val record = accumulateReadRecordDetail(
            current = null,
            bookName = "书A",
            date = "2026-11-27",
            deviceId = "dev",
            readTime = 5_000L,
            lastRead = 1_000L
        )
        assertEquals("书A", record.bookName)
        assertEquals("2026-11-27", record.date)
        assertEquals("dev", record.deviceId)
        assertEquals(5_000L, record.readTime)
        assertEquals(1_000L, record.lastRead)
    }

    @Test
    fun laterDeltaAccumulatesAndKeepsNewestTimestamp() {
        val current = ReadRecordDetail("dev", "书A", "2026-11-27", readTime = 5_000L, lastRead = 1_000L)
        val record = accumulateReadRecordDetail(current, "书A", "2026-11-27", "dev", 2_000L, 900L)
        assertEquals(7_000L, record.readTime)
        assertEquals(1_000L, record.lastRead)
    }

    @Test
    fun newerTimestampWins() {
        val current = ReadRecordDetail("dev", "书A", "2026-11-27", readTime = 5_000L, lastRead = 1_000L)
        val record = accumulateReadRecordDetail(current, "书A", "2026-11-27", "dev", 0L, 3_000L)
        assertEquals(5_000L, record.readTime)
        assertEquals(3_000L, record.lastRead)
    }
}
