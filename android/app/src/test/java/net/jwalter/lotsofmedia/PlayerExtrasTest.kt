package net.jwalter.lotsofmedia

import net.jwalter.lotsofmedia.playback.LanguagePreference
import net.jwalter.lotsofmedia.playback.PlaybackDiagnostics
import net.jwalter.lotsofmedia.playback.ScrubPreviews
import net.jwalter.lotsofmedia.plex.PlexPart
import net.jwalter.lotsofmedia.plex.PlexStream
import net.jwalter.lotsofmedia.support.SettingsTransfer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PlayerExtrasTest {
    private fun part(vararg streams: PlexStream) = PlexPart(1, null, null, null, null, null, streams.toList())

    @Test fun languageMatchesAudioAndPrefersFullSubtitles() {
        val p = part(
            PlexStream(10, 2, languageCode = "eng", selected = true),
            PlexStream(11, 2, languageCode = "fra"),
            PlexStream(20, 3, languageCode = "fra", forced = true),
            PlexStream(21, 3, languageCode = "fra"),
        )
        assertEquals(LanguagePreference.Change(11, 21), LanguagePreference.change(p, "fra", "fra"))
        assertNull(LanguagePreference.change(p, "eng", null))
        // Already off: nothing to do. Selected subtitle and "off": turn it off.
        assertNull(LanguagePreference.change(p, null, "off"))
        val on = part(PlexStream(20, 3, languageCode = "eng", selected = true))
        assertEquals(LanguagePreference.Change(subtitleStreamID = 0), LanguagePreference.change(on, null, "off"))
    }

    @Test fun parsesBifFrames() {
        val frames = listOf(byteArrayOf(1, 2, 3), byteArrayOf(4, 5))
        val count = frames.size
        val header = 64 + (count + 1) * 8
        val buf = ByteBuffer.allocate(header + frames.sumOf { it.size }).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(byteArrayOf(0x89.toByte(), 0x42, 0x49, 0x46, 0x0D, 0x0A, 0x1A, 0x0A))
        buf.putInt(12, count)
        buf.putInt(16, 10_000)
        var offset = header
        for (i in 0..count) {
            buf.putInt(64 + i * 8, if (i == count) -1 else i)
            buf.putInt(64 + i * 8 + 4, offset)
            if (i < count) offset += frames[i].size
        }
        buf.position(header)
        frames.forEach { buf.put(it) }
        val parsed = ScrubPreviews.parseBif(buf.array())!!
        assertEquals(listOf(0, 10_000), parsed.map { it.first })
        assertEquals(header until header + 3, parsed[0].second)
        assertNull(ScrubPreviews.parseBif(ByteArray(80)))
    }

    @Test fun reportsNeverCarryTokens() {
        val text = "https://x/a?X-Plex-Token=abc123&b=1 token=zzz api_key=secret"
        val out = PlaybackDiagnostics.redact(text)
        assertFalse(out.contains("abc123"))
        assertFalse(out.contains("secret"))
        assertTrue(out.contains("X-Plex-Token=REDACTED"))
    }

    @Test fun backupsLeaveOutSessionKeys() {
        assertFalse(SettingsTransfer.isTransferable("selectedServerID"))
        assertFalse(SettingsTransfer.isTransferable("accountToken"))
        assertFalse(SettingsTransfer.isTransferable("live.recent.abc"))
        assertTrue(SettingsTransfer.isTransferable("favorites.1:a4:none"))
        assertTrue(SettingsTransfer.isTransferable("playback.music.crossfade"))
    }
}
