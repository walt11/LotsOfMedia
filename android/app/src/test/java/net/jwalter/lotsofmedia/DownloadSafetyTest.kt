package net.jwalter.lotsofmedia

import net.jwalter.lotsofmedia.downloads.DownloadManager
import net.jwalter.lotsofmedia.downloads.DownloadRecord
import net.jwalter.lotsofmedia.downloads.ViewerProgress
import net.jwalter.lotsofmedia.plex.LenientJson
import org.junit.Assert.*
import org.junit.Test

class DownloadSafetyTest {
    @Test fun acknowledgementsArePerViewerAndRevision() {
        val first = ViewerProgress(200, false, true)
        val next = ViewerProgress(300, false, true)
        val record = DownloadRecord("id", "server", "movie", "{}", viewers = mapOf("a" to next, "b" to first))
        assertEquals(record, record.acknowledge("a", first.revision))
        val saved = record.acknowledge("a", next.revision)
        assertTrue(saved.pending)
        assertFalse(saved.viewers.getValue("a").pending)
        assertEquals(first, saved.viewers["b"])
        assertFalse(saved.acknowledge("b", first.revision).pending)
    }

    @Test fun legacyProgressIsPreservedWithoutAssigningAnOwner() {
        val record = LenientJson.decodeFromString(DownloadRecord.serializer(),
            """{"id":"d","serverID":"s","ratingKey":"1","metadataJson":"{}","unsyncedOffset":12,"viewOffset":12}""")
        assertTrue(record.pending)
        assertTrue(record.viewers.isEmpty())
        assertEquals(12, record.legacyOffset)
    }

    @Test fun cleanupUsesCompletionAndRetainsPendingRewatches() {
        val old = ViewerProgress(0, true, false, completedAt = 10)
        val pending = ViewerProgress(80, false, true)
        val base = DownloadRecord("d", "s", "1", "{}", state = DownloadRecord.State.COMPLETED,
            addedAt = 1, viewers = mapOf("a" to old))
        assertFalse(base.expiredFor("a", 5))
        assertFalse(base.expiredFor("b", 20))
        assertTrue(base.expiredFor("a", 20))
        assertFalse(base.copy(viewers = base.viewers + ("b" to pending)).expiredFor("a", 20))
        assertFalse(base.copy(viewers = mapOf("a" to old.copy(offset = 50))).expiredFor("a", 20))
    }

    @Test fun rangesMustBeContiguousAndWithinTotal() {
        assertEquals(150L to 300L, DownloadManager.checkedRange("bytes 100-149/300", 100))
        for (bad in listOf(null, "bytes 0-149/300", "bytes 100-300/300", "bytes 100-99/300", "bytes 100-299/*")) {
            assertTrue(runCatching { DownloadManager.checkedRange(bad, 100) }.isFailure)
        }
    }
}
