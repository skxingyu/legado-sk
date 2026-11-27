package io.legado.app.help.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CacheMaintenanceRulesTest {

    private val rules = CacheMaintenance.CacheMaintenanceRules

    @Test
    fun keepsEveryLegalCacheNameAndDropsOnlyRealOrphans() {
        val legal = setOf("c-abc.nb", "12-deadbeef.nb")
        val orphans = rules.findOrphanSubjects(
            cachedEntryNames = listOf("c-abc.nb", "12-deadbeef.nb", "99-oldhash.nb", "cache_manifest.json"),
            legalFileNames = legal,
            exemptSubject = rules.MANIFEST_SUBJECT
        )
        assertEquals(listOf("99-oldhash.nb"), orphans)
    }

    @Test
    fun unknownChapterListDeletesNothing() {
        assertEquals(
            emptyList<String>(),
            rules.findOrphanSubjects(listOf("a.nb"), emptySet(), rules.MANIFEST_SUBJECT)
        )
    }

    @Test
    fun parsesOwnWordCountFormatsAndRefusesGuesses() {
        assertEquals(12, rules.parseStoredWordCount("12字"))
        assertEquals(15000, rules.parseStoredWordCount("1.5万字"))
        assertEquals(3210, rules.parseStoredWordCount("3210"))
        assertNull(rules.parseStoredWordCount("约321.5万字"))
        assertNull(rules.parseStoredWordCount(""))
        assertNull(rules.parseStoredWordCount(null))
    }
}
