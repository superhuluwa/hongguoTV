package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineRetryQueueTest {
    @Test fun `retry requested while old work is active stays queued until idle`() {
        val queue = OfflineRetryQueue()
        queue.request("series", setOf("2"))

        assertNull(queue.takeIfIdle("series", active = true, availableFailed = setOf("2")))
        assertEquals(listOf("series"), queue.seriesIds())
        assertEquals(setOf("2"), queue.takeIfIdle("series", active = false, availableFailed = setOf("2")))
        assertTrue(queue.seriesIds().isEmpty())
    }

    @Test fun `retry-all merges with single retry and only retries failures still available`() {
        val queue = OfflineRetryQueue()
        queue.request("series", setOf("2"))
        queue.request("series", setOf("3"), all = true)

        assertEquals(setOf("2", "4"), queue.takeIfIdle("series", active = false, availableFailed = setOf("2", "4")))
        assertTrue(queue.seriesIds().isEmpty())
    }

    @Test fun `clearing a paused or removed series drops its stale retry intent`() {
        val queue = OfflineRetryQueue()
        queue.request("series", setOf("2"))
        queue.clear("series")

        assertNull(queue.takeIfIdle("series", active = false, availableFailed = setOf("2")))
        assertFalse(queue.seriesIds().contains("series"))
    }
}
