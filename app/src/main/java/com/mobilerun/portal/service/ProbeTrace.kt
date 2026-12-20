package com.mobilerun.portal.service

import java.util.UUID

/** Limit logcat traffic independently of whether the client gets timing headers. */
internal class ProbeLogBudget {
    private var windowAt = -1L
    private var count = 0

    @Synchronized fun acquire(now: Long): Boolean {
        if (windowAt < 0 || now - windowAt >= 60_000) {
            windowAt = now
            count = 0
        }
        if (count >= 120) return false
        count++
        return true
    }
}

internal class ProbeTrace private constructor(
    private val route: String,
    private val id: String,
    private val receivedAt: Long,
    private val workerAt: Long,
    private val startAt: Long,
    val logEnabled: Boolean,
) {
    companion object {
        private val routes = setOf("/device_status", "/version", "/ping", "/state_full")
        private val uuidV4 = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

        fun create(
            route: String, candidate: String?, expectedToken: String, suppliedToken: String?,
            receivedAt: Long, workerAt: Long, startAt: Long, budget: ProbeLogBudget,
        ): ProbeTrace? {
            if (route !in routes) return null
            val id = candidate?.takeIf {
                uuidV4.matches(it) && !it.equals(expectedToken, ignoreCase = true) &&
                    !it.equals(suppliedToken, ignoreCase = true)
            } ?: UUID.randomUUID().toString()
            return ProbeTrace(route, id, receivedAt, workerAt, startAt, budget.acquire(startAt))
        }
    }

    private fun prefix() = "probe id=$id route=$route"

    fun startLine() = "${prefix()} receivedMs=$receivedAt workerMs=$workerAt startMs=$startAt"

    fun finishLine(now: Long) = "${prefix()} finishMs=$now totalMs=${now - receivedAt}"

    // The handler duration ends at response construction. finishMs also covers socket writes.
    fun responseHeaders(now: Long) = "X-Request-ID: $id\r\n" +
        "Server-Timing: queue;dur=${workerAt - receivedAt}, headers;dur=${startAt - workerAt}, " +
        "handler;dur=${now - startAt}\r\n"
}
