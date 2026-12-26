package com.mobilerun.portal.call

import android.os.Build
import android.telecom.Call
import android.telecom.InCallService
import android.telecom.VideoProfile
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Optional Android [InCallService] bound by the Telecom framework ONLY when the user explicitly
 * grants `ROLE_DIALER` to Mobilerun Portal. When Portal is not the default dialer, this service
 * is never bound and has zero impact on accessibility or virtual display functionality.
 */
class PortalInCallService : InCallService() {
    private val callHandles = ConcurrentHashMap<Call, AndroidManagedCallHandle>()
    private val callCallbacks = ConcurrentHashMap<Call, Call.Callback>()

    override fun onCreate() {
        super.onCreate()
        activeService.set(this)
    }

    override fun onDestroy() {
        activeService.compareAndSet(this, null)
        for ((call, callback) in callCallbacks) {
            runCatching { call.unregisterCallback(callback) }
        }
        callCallbacks.clear()
        callHandles.clear()
        super.onDestroy()
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        val handle = AndroidManagedCallHandle(call)
        callHandles[call] = handle
        val snapshot = PortalCallRegistry.shared.onCallAdded(handle)

        val callback = object : Call.Callback() {
            override fun onStateChanged(call: Call, state: Int) {
                val mappedState = mapTelecomState(state)
                val bgActive = if (state == TELECOM_STATE_AUDIO_PROCESSING) true else null
                val updated = PortalCallRegistry.shared.onCallStateChanged(
                    handle = handle,
                    newState = mappedState,
                    backgroundAudioActive = bgActive,
                )
                if (updated != null && updated.silent &&
                    !updated.backgroundAudioActive &&
                    (state == Call.STATE_ACTIVE || state == Call.STATE_RINGING)
                ) {
                    applySilentTakeover(updated.callId, handle)
                }
            }
        }
        callCallbacks[call] = callback
        call.registerCallback(callback)

        val initialState = readState(call)
        if (initialState == TELECOM_STATE_AUDIO_PROCESSING) {
            PortalCallRegistry.shared.updateState(
                callId = snapshot.callId,
                newState = CallSnapshot.STATE_ACTIVE,
                backgroundAudioActive = true,
            )
        } else if (snapshot.silent &&
            (initialState == Call.STATE_ACTIVE || initialState == Call.STATE_RINGING)
        ) {
            applySilentTakeover(snapshot.callId, handle)
        }
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        callCallbacks.remove(call)?.let { cb ->
            runCatching { call.unregisterCallback(cb) }
        }
        callHandles.remove(call)?.let { handle ->
            PortalCallRegistry.shared.onCallRemoved(handle)
        }
    }

    private fun applySilentTakeover(callId: String, handle: AndroidManagedCallHandle) {
        val entered = handle.enterBackgroundAudioProcessing()
        if (entered) {
            PortalCallRegistry.shared.updateState(callId = callId, backgroundAudioActive = true)
        }
    }

    private class AndroidManagedCallHandle(private val call: Call) : ManagedCallHandle {
        override val number: String
            get() = call.details?.handle?.schemeSpecificPart.orEmpty()

        override val state: String
            get() = mapTelecomState(readState(call))

        override val direction: String
            get() {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    return when (call.details?.callDirection) {
                        Call.Details.DIRECTION_INCOMING -> CallSnapshot.DIRECTION_INCOMING
                        else -> CallSnapshot.DIRECTION_OUTGOING
                    }
                }
                return if (readState(call) == Call.STATE_RINGING) {
                    CallSnapshot.DIRECTION_INCOMING
                } else {
                    CallSnapshot.DIRECTION_OUTGOING
                }
            }

        override fun answer() {
            runCatching { call.answer(VideoProfile.STATE_AUDIO_ONLY) }
                .onFailure { Log.w(TAG, "Call.answer failed", it) }
        }

        override fun reject(reason: String?) {
            runCatching { call.reject(false, reason) }
                .onFailure { Log.w(TAG, "Call.reject failed", it) }
        }

        override fun disconnect() {
            runCatching { call.disconnect() }
                .onFailure { Log.w(TAG, "Call.disconnect failed", it) }
        }

        override fun hold() {
            runCatching { call.hold() }
                .onFailure { Log.w(TAG, "Call.hold failed", it) }
        }

        override fun unhold() {
            runCatching { call.unhold() }
                .onFailure { Log.w(TAG, "Call.unhold failed", it) }
        }

        override fun playDtmfTone(digit: Char) {
            runCatching { call.playDtmfTone(digit) }
                .onFailure { Log.w(TAG, "Call.playDtmfTone failed", it) }
        }

        override fun stopDtmfTone() {
            runCatching { call.stopDtmfTone() }
                .onFailure { Log.w(TAG, "Call.stopDtmfTone failed", it) }
        }

        override fun enterBackgroundAudioProcessing(): Boolean =
            BackgroundAudioReflection.enter(call)

        override fun exitBackgroundAudioProcessing(shouldRing: Boolean): Boolean =
            BackgroundAudioReflection.exit(call, shouldRing)
    }

    companion object {
        private const val TAG = "PortalInCallService"
        // android.telecom.Call.STATE_AUDIO_PROCESSING (API 30+) and STATE_SIMULATED_RINGING (API 30+)
        internal const val TELECOM_STATE_AUDIO_PROCESSING = 12
        internal const val TELECOM_STATE_SIMULATED_RINGING = 13
        private val activeService = AtomicReference<PortalInCallService?>(null)

        fun isBound(): Boolean = activeService.get() != null

        @Suppress("DEPRECATION")
        private fun readState(call: Call): Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                call.details?.state ?: call.state
            } else {
                call.state
            }

        internal fun mapTelecomState(telecomState: Int): String = when (telecomState) {
            Call.STATE_NEW,
            Call.STATE_DIALING,
            Call.STATE_CONNECTING,
            Call.STATE_SELECT_PHONE_ACCOUNT,
            Call.STATE_PULLING_CALL -> CallSnapshot.STATE_DIALING
            Call.STATE_RINGING,
            TELECOM_STATE_SIMULATED_RINGING -> CallSnapshot.STATE_RINGING
            Call.STATE_ACTIVE,
            TELECOM_STATE_AUDIO_PROCESSING -> CallSnapshot.STATE_ACTIVE
            Call.STATE_HOLDING -> CallSnapshot.STATE_HOLDING
            Call.STATE_DISCONNECTING,
            Call.STATE_DISCONNECTED -> CallSnapshot.STATE_ENDED
            else -> CallSnapshot.STATE_DIALING
        }
    }
}
