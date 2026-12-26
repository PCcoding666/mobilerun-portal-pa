package com.mobilerun.portal.call

import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Abstraction over [android.telecom.Call] so call control and silent background audio logic
 * can be unit-tested on pure JVM without Android framework stubs.
 */
interface ManagedCallHandle {
    val number: String
    val state: String
    val direction: String
    fun answer()
    fun reject(reason: String? = null)
    fun disconnect()
    fun hold()
    fun unhold()
    fun playDtmfTone(digit: Char)
    fun stopDtmfTone()
    fun enterBackgroundAudioProcessing(): Boolean
    fun exitBackgroundAudioProcessing(shouldRing: Boolean = false): Boolean
}

data class CallSnapshot(
    val callId: String,
    val state: String,
    val to: String,
    val direction: String,
    val silent: Boolean,
    val backgroundAudioActive: Boolean,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val endedAtMs: Long? = null,
) {
    val isActiveOrPending: Boolean
        get() = state != STATE_ENDED

    fun toJson(): JSONObject =
        JSONObject()
            .put("callId", callId)
            .put("state", state)
            .put("to", to)
            .put("direction", direction)
            .put("silent", silent)
            .put("backgroundAudioActive", backgroundAudioActive)
            .put("createdAtMs", createdAtMs)
            .put("updatedAtMs", updatedAtMs)
            .put("endedAtMs", endedAtMs ?: JSONObject.NULL)

    companion object {
        const val STATE_DIALING = "dialing"
        const val STATE_RINGING = "ringing"
        const val STATE_ACTIVE = "active"
        const val STATE_HOLDING = "holding"
        const val STATE_ENDED = "ended"

        const val DIRECTION_OUTGOING = "outgoing"
        const val DIRECTION_INCOMING = "incoming"
    }
}

/**
 * Thread-safe registry maintaining active and recent call states, timestamps, silent flags,
 * and live [ManagedCallHandle] bindings shared across [PortalInCallService],
 * [PortalCallController], HTTP endpoints, and `/pa/call/ws` sessions.
 */
class PortalCallRegistry(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class Entry(
        var snapshot: CallSnapshot,
        var handle: ManagedCallHandle? = null,
    )

    private data class PendingOutgoing(
        val callId: String,
        val normalizedNumber: String,
        val silent: Boolean,
        val createdAtMs: Long,
    )

    private val idCounter = AtomicLong(0L)
    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val handleToCallId = HashMap<ManagedCallHandle, String>()
    private var pendingOutgoing: PendingOutgoing? = null
    private val listeners = CopyOnWriteArrayList<(CallSnapshot) -> Unit>()

    fun addListener(listener: (CallSnapshot) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (CallSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    /**
     * Registers an outgoing call initiated by [PortalCallController.place] before
     * [PortalInCallService.onCallAdded] fires so the caller immediately receives a stable [callId].
     */
    fun registerPendingOutgoing(to: String, silent: Boolean): CallSnapshot {
        val now = clockMs()
        val normalized = PortalCallValidators.normalizePhoneNumber(to)
        val snapshot = synchronized(lock) {
            val callId = nextCallId()
            val snap = CallSnapshot(
                callId = callId,
                state = CallSnapshot.STATE_DIALING,
                to = to.trim(),
                direction = CallSnapshot.DIRECTION_OUTGOING,
                silent = silent,
                backgroundAudioActive = false,
                createdAtMs = now,
                updatedAtMs = now,
            )
            entries[callId] = Entry(snap, handle = null)
            pendingOutgoing = PendingOutgoing(callId, normalized, silent, now)
            trimHistoryLocked()
            snap
        }
        notifyListeners(snapshot)
        return snapshot
    }

    /**
     * Marks a pending outgoing call ended if platform call placement failed before Telecom attached.
     */
    fun failPendingOutgoing(callId: String): CallSnapshot? {
        val updated = synchronized(lock) {
            val entry = entries[callId] ?: return null
            if (pendingOutgoing?.callId == callId) {
                pendingOutgoing = null
            }
            if (entry.snapshot.state == CallSnapshot.STATE_ENDED) {
                return entry.snapshot
            }
            val now = clockMs()
            val snap = entry.snapshot.copy(
                state = CallSnapshot.STATE_ENDED,
                updatedAtMs = now,
                endedAtMs = now,
            )
            entry.snapshot = snap
            snap
        }
        notifyListeners(updated)
        return updated
    }

    /**
     * Attaches a live [ManagedCallHandle] from [PortalInCallService.onCallAdded].
     * Reconciles with a matching pending outgoing call when present so [callId] stays stable.
     */
    fun onCallAdded(handle: ManagedCallHandle, defaultSilent: Boolean = false): CallSnapshot {
        val now = clockMs()
        val normalized = PortalCallValidators.normalizePhoneNumber(handle.number)
        val snapshot = synchronized(lock) {
            val existingId = handleToCallId[handle]
            if (existingId != null) {
                val entry = entries[existingId]!!
                val snap = entry.snapshot.copy(
                    state = handle.state,
                    updatedAtMs = now,
                    endedAtMs = if (handle.state == CallSnapshot.STATE_ENDED) now else entry.snapshot.endedAtMs,
                )
                entry.snapshot = snap
                return@synchronized snap
            }

            val pending = pendingOutgoing
            val matchedPending = pending != null &&
                handle.direction == CallSnapshot.DIRECTION_OUTGOING &&
                (now - pending.createdAtMs) <= PENDING_OUTGOING_TTL_MS &&
                (pending.normalizedNumber == normalized || normalized.isEmpty())

            val callId = if (matchedPending) {
                pendingOutgoing = null
                pending!!.callId
            } else {
                nextCallId()
            }

            val existing = entries[callId]
            val snap = if (existing != null) {
                existing.snapshot.copy(
                    state = handle.state,
                    to = existing.snapshot.to.ifBlank { handle.number },
                    updatedAtMs = now,
                    endedAtMs = if (handle.state == CallSnapshot.STATE_ENDED) now else null,
                )
            } else {
                CallSnapshot(
                    callId = callId,
                    state = handle.state,
                    to = handle.number,
                    direction = handle.direction,
                    silent = defaultSilent,
                    backgroundAudioActive = false,
                    createdAtMs = now,
                    updatedAtMs = now,
                    endedAtMs = if (handle.state == CallSnapshot.STATE_ENDED) now else null,
                )
            }
            entries[callId] = Entry(snap, handle)
            handleToCallId[handle] = callId
            trimHistoryLocked()
            snap
        }
        notifyListeners(snapshot)
        return snapshot
    }

    fun onCallStateChanged(
        handle: ManagedCallHandle,
        newState: String,
        backgroundAudioActive: Boolean? = null,
    ): CallSnapshot? {
        val now = clockMs()
        val snapshot = synchronized(lock) {
            val callId = handleToCallId[handle] ?: return null
            val entry = entries[callId] ?: return null
            val snap = entry.snapshot.copy(
                state = newState,
                backgroundAudioActive = when {
                    newState == CallSnapshot.STATE_ENDED -> false
                    backgroundAudioActive != null -> backgroundAudioActive
                    else -> entry.snapshot.backgroundAudioActive
                },
                updatedAtMs = now,
                endedAtMs = if (newState == CallSnapshot.STATE_ENDED) {
                    entry.snapshot.endedAtMs ?: now
                } else {
                    null
                },
            )
            entry.snapshot = snap
            snap
        }
        notifyListeners(snapshot)
        return snapshot
    }

    fun onCallRemoved(handle: ManagedCallHandle): CallSnapshot? {
        val now = clockMs()
        val snapshot = synchronized(lock) {
            val callId = handleToCallId.remove(handle) ?: return null
            val entry = entries[callId] ?: return null
            entry.handle = null
            if (pendingOutgoing?.callId == callId) {
                pendingOutgoing = null
            }
            val snap = entry.snapshot.copy(
                state = CallSnapshot.STATE_ENDED,
                backgroundAudioActive = false,
                updatedAtMs = now,
                endedAtMs = entry.snapshot.endedAtMs ?: now,
            )
            entry.snapshot = snap
            snap
        }
        notifyListeners(snapshot)
        return snapshot
    }

    fun updateState(
        callId: String,
        newState: String? = null,
        silent: Boolean? = null,
        backgroundAudioActive: Boolean? = null,
    ): CallSnapshot? {
        val now = clockMs()
        val snapshot = synchronized(lock) {
            val entry = entries[callId] ?: return null
            val resolvedState = newState ?: entry.snapshot.state
            val snap = entry.snapshot.copy(
                state = resolvedState,
                silent = silent ?: entry.snapshot.silent,
                backgroundAudioActive = backgroundAudioActive ?: entry.snapshot.backgroundAudioActive,
                updatedAtMs = now,
                endedAtMs = if (resolvedState == CallSnapshot.STATE_ENDED) {
                    entry.snapshot.endedAtMs ?: now
                } else {
                    entry.snapshot.endedAtMs
                },
            )
            entry.snapshot = snap
            if (resolvedState == CallSnapshot.STATE_ENDED && pendingOutgoing?.callId == callId) {
                pendingOutgoing = null
            }
            snap
        }
        notifyListeners(snapshot)
        return snapshot
    }

    fun getSnapshot(callId: String): CallSnapshot? = synchronized(lock) {
        entries[callId]?.snapshot
    }

    fun getHandle(callId: String): ManagedCallHandle? = synchronized(lock) {
        entries[callId]?.handle
    }

    fun findCallIdByHandle(handle: ManagedCallHandle): String? = synchronized(lock) {
        handleToCallId[handle]
    }

    fun activeCall(): CallSnapshot? = synchronized(lock) {
        entries.values.lastOrNull { it.snapshot.isActiveOrPending }?.snapshot
    }

    fun resolveTarget(callId: String?): Pair<CallSnapshot, ManagedCallHandle?>? = synchronized(lock) {
        val entry = if (!callId.isNullOrBlank()) {
            entries[callId]
        } else {
            entries.values.lastOrNull { it.snapshot.isActiveOrPending }
        } ?: return null
        entry.snapshot to entry.handle
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            handleToCallId.clear()
            pendingOutgoing = null
        }
    }

    private fun nextCallId(): String = "call-${idCounter.incrementAndGet()}"

    private fun trimHistoryLocked() {
        while (entries.size > MAX_RETAINED_CALLS) {
            val oldestEndedKey = entries.entries
                .firstOrNull { !it.value.snapshot.isActiveOrPending }
                ?.key ?: break
            entries.remove(oldestEndedKey)
        }
    }

    private fun notifyListeners(snapshot: CallSnapshot) {
        for (listener in listeners) {
            runCatching { listener(snapshot) }
        }
    }

    companion object {
        private const val PENDING_OUTGOING_TTL_MS = 15_000L
        private const val MAX_RETAINED_CALLS = 32

        val shared: PortalCallRegistry = PortalCallRegistry()
    }
}
