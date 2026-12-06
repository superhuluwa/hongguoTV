// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test

class PlaybackComfortTest {
    @Test fun `time limit uses elapsed clock and fires once including paused time`() {
        var now=100L; val timer=SleepTimer { now }
        timer.afterMinutes(15); now+=899999
        assertFalse(timer.poll()); assertEquals("1 分钟后",timer.label())
        now++; assertTrue(timer.poll()); assertFalse(timer.active); assertFalse(timer.poll())
    }
    @Test fun `episode limit only consumes ends and replacing or cancelling disarms it`() {
        var now=0L; val timer=SleepTimer { now }
        timer.afterEpisodes(3); now=1000000
        assertFalse(timer.poll()); assertFalse(timer.episodeEnded()); assertFalse(timer.episodeEnded())
        assertTrue(timer.episodeEnded()); assertFalse(timer.episodeEnded())
        timer.afterEpisodes(5); timer.afterMinutes(1); assertEquals(0,timer.episodesLeft)
        timer.cancel(); now+=60000; assertFalse(timer.poll())
        timer.afterMinutes(1); timer.afterEpisodes(1); now+=60000
        assertFalse(timer.poll()); assertTrue(timer.episodeEnded())
    }
    @Test fun `elapsed timer also wins at episode transition`() {
        var now=0L; val timer=SleepTimer { now }; timer.afterMinutes(1); now=60000
        assertTrue(timer.episodeEnded()); assertFalse(timer.active)
        assertTrue(runCatching { timer.afterMinutes(0) }.isFailure)
        assertTrue(runCatching { timer.afterEpisodes(11) }.isFailure)
        assertEquals(VideoFrameMode.FIT,VideoFrameMode.fromStored("unknown"))
    }

    @Test fun `sleep close durations replace one another and expire at the selected deadline`() {
        var now = 43L
        val timer = SleepTimer { now }
        val limits = mapOf(SleepCloseOption.MINUTES_15 to 15, SleepCloseOption.MINUTES_30 to 30,
            SleepCloseOption.MINUTES_60 to 60, SleepCloseOption.MINUTES_90 to 90)
        for ((option, minutes) in limits) {
            SleepCloseOption.CURRENT_EPISODE.applyTo(timer)
            option.applyTo(timer)
            assertEquals(0, timer.episodesLeft)
            assertEquals(minutes * 60_000L, timer.remainingMillis())
            now += minutes * 60_000L - 1
            assertFalse(timer.episodeEnded())
            now++
            assertTrue(timer.poll())
            assertFalse(timer.poll())
        }
    }

    @Test fun `sleep close at episode end is one shot and can be cancelled`() {
        val timer = SleepTimer { 0L }
        SleepCloseOption.MINUTES_90.applyTo(timer)
        SleepCloseOption.CURRENT_EPISODE.applyTo(timer)
        assertNull(timer.remainingMillis())
        assertEquals(SleepCloseOption.CURRENT_EPISODE.label, SleepCloseOption.status(timer))
        assertFalse(timer.poll())
        assertTrue(timer.episodeEnded())
        assertFalse(timer.episodeEnded())
        SleepCloseOption.CURRENT_EPISODE.applyTo(timer)
        SleepCloseOption.OFF.applyTo(timer)
        assertFalse(timer.active)
        assertFalse(timer.episodeEnded())
    }

    @Test fun `skip marks round trip and ignore malformed entries`() {
        val marks=linkedMapOf("123" to SkipMark(30,90),"bad id" to SkipMark(10,10),"456" to SkipMark(0,45))
        val decoded=SkipMarks.decode(SkipMarks.encode(marks))
        assertEquals(mapOf("123" to SkipMark(30,90),"456" to SkipMark(0,45)),decoded)
        assertTrue(SkipMarks.decode("not json").isEmpty())
        assertTrue(SkipMarks.decode(null).isEmpty())
        assertTrue(SkipMarks.decode("""{"123":{"intro":-1,"outro":5},"456":{"intro":601,"outro":0}}""").isEmpty())
    }

    @Test fun `setting an empty mark removes the entry and oldest entries are trimmed`() {
        var marks=linkedMapOf<String,SkipMark>()
        marks=SkipMarks.set(marks,"1",SkipMark(30,0))
        marks=SkipMarks.set(marks,"2",SkipMark(0,60))
        assertEquals(SkipMark(30,0),marks["1"])
        marks=SkipMarks.set(marks,"1",SkipMark(0,0))
        assertFalse(marks.containsKey("1"))
        marks=SkipMarks.set(marks,"1",null)
        assertEquals(listOf("2"),marks.keys.toList())
        repeat(SkipMarks.MAX_ENTRIES+5) { marks=SkipMarks.set(marks,"id$it",SkipMark(10,10)) }
        assertEquals(SkipMarks.MAX_ENTRIES,marks.size)
        assertFalse(marks.containsKey("2"))
    }

    @Test fun `skip mark bounds are enforced`() {
        assertTrue(runCatching { SkipMark(-1,0) }.isFailure)
        assertTrue(runCatching { SkipMark(0,601) }.isFailure)
        assertTrue(SkipMark(0,0).empty)
        assertFalse(SkipMark(0,1).empty)
    }
}
