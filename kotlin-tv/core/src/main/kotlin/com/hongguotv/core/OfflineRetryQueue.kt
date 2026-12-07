package com.hongguotv.core

/**
 * Queues retry intent until the caller confirms that the previous work for a series is idle.
 * Requests are merged so a rapid single-episode retry and retry-all action cannot be lost.
 */
class OfflineRetryQueue {
    private data class Request(var all: Boolean, val episodeIds: MutableSet<String>)

    private val requests = linkedMapOf<String, Request>()

    fun request(seriesId: String, episodeIds: Set<String>, all: Boolean = false) {
        if (episodeIds.isEmpty() && !all) return
        val request = requests.getOrPut(seriesId) { Request(false, linkedSetOf()) }
        request.all = request.all || all
        request.episodeIds += episodeIds
    }

    /** Returns null while old work is still draining; the request remains queued. */
    fun takeIfIdle(seriesId: String, active: Boolean, availableFailed: Set<String>): Set<String>? {
        if (active) return null
        val request = requests.remove(seriesId) ?: return null
        return if (request.all) availableFailed else request.episodeIds intersect availableFailed
    }

    fun clear(seriesId: String) {
        requests.remove(seriesId)
    }

    fun seriesIds(): List<String> = requests.keys.toList()
}
