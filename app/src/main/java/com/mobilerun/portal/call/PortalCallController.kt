package com.mobilerun.portal.call

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.TelecomManager
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Reflection wrapper for `android.telecom.Call.enterBackgroundAudioProcessing()` /
 * `exitBackgroundAudioProcessing(boolean)` so handset speaker and microphone remain silent
 * during AI voice calls. Gracefully degrades with a warning log when unavailable on a ROM.
 */
object BackgroundAudioReflection {
    private const val TAG = "PortalBackgroundAudio"
    @Volatile
    private var exemptionAttempted = false

    fun enter(callObject: Any): Boolean {
        ensureHiddenApiExemption()
        return try {
            val method = callObject.javaClass.getMethod("enterBackgroundAudioProcessing")
            method.invoke(callObject)
            true
        } catch (t: Throwable) {
            runCatching { Log.w(TAG, "enterBackgroundAudioProcessing unavailable; degrading gracefully: ${t.javaClass.simpleName}: ${t.message}") }
            false
        }
    }

    fun exit(callObject: Any, shouldRing: Boolean = false): Boolean {
        ensureHiddenApiExemption()
        return try {
            val method = callObject.javaClass.getMethod(
                "exitBackgroundAudioProcessing",
                Boolean::class.javaPrimitiveType,
            )
            method.invoke(callObject, shouldRing)
            true
        } catch (t: Throwable) {
            runCatching { Log.w(TAG, "exitBackgroundAudioProcessing unavailable; degrading gracefully: ${t.javaClass.simpleName}: ${t.message}") }
            false
        }
    }

    private fun ensureHiddenApiExemption() {
        if (exemptionAttempted) return
        exemptionAttempted = true
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                HiddenApiBypass.addHiddenApiExemptions("Landroid/telecom/Call;")
            }
        }
    }
}

sealed class CallActionResult {
    data class Success(val payload: JSONObject) : CallActionResult()
    data class Error(val httpStatus: Int, val code: String, val message: String) : CallActionResult()
}

sealed class PlaceCallOutcome {
    object Initiated : PlaceCallOutcome()
    data class Failed(val code: String, val message: String, val httpStatus: Int = 502) : PlaceCallOutcome()
}

interface CallPlatformBridge {
    fun isDefaultDialer(): Boolean
    fun placeOutgoingCall(normalizedNumber: String, silent: Boolean): PlaceCallOutcome
}

class AndroidCallPlatformBridge(context: Context) : CallPlatformBridge {
    private val appContext = context.applicationContext

    override fun isDefaultDialer(): Boolean = PortalCallRoleHelper.isDefaultDialer(appContext)

    override fun placeOutgoingCall(normalizedNumber: String, silent: Boolean): PlaceCallOutcome {
        if (!isDefaultDialer()) {
            return PlaceCallOutcome.Failed(
                code = PortalCallController.ERR_DEFAULT_DIALER_REQUIRED,
                message = "Portal must be set as the optional default dialer before placing calls",
                httpStatus = 409,
            )
        }
        val hasCallPermission = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.CALL_PHONE,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasCallPermission) {
            return PlaceCallOutcome.Failed(
                code = "call_permission_required",
                message = "CALL_PHONE permission is not granted",
                httpStatus = 403,
            )
        }
        val telecom = appContext.getSystemService(TelecomManager::class.java)
            ?: return PlaceCallOutcome.Failed(
                code = "telecom_unavailable",
                message = "TelecomManager system service is unavailable",
                httpStatus = 503,
            )
        return try {
            val uri = Uri.fromParts("tel", normalizedNumber, null)
            val extras = Bundle().apply {
                putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, false)
            }
            @Suppress("MissingPermission")
            telecom.placeCall(uri, extras)
            PlaceCallOutcome.Initiated
        } catch (t: Throwable) {
            runCatching { Log.e(TAG, "TelecomManager.placeCall failed", t) }
            PlaceCallOutcome.Failed(
                code = "place_call_failed",
                message = t.message ?: t.toString(),
                httpStatus = 502,
            )
        }
    }

    companion object {
        private const val TAG = "AndroidCallBridge"
    }
}

object PortalCallRoleHelper {
    fun isDefaultDialer(context: Context): Boolean {
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = appContext.getSystemService(RoleManager::class.java)
            if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_DIALER)) {
                return roleManager.isRoleHeld(RoleManager.ROLE_DIALER)
            }
        }
        val telecom = appContext.getSystemService(TelecomManager::class.java)
        return telecom?.defaultDialerPackage == appContext.packageName
    }

    fun createRequestDefaultDialerIntent(context: Context): Intent? {
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = appContext.getSystemService(RoleManager::class.java)
            if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_DIALER)) {
                return roleManager.createRequestRoleIntent(RoleManager.ROLE_DIALER)
            }
        }
        return Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER).apply {
            putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, appContext.packageName)
        }
    }
}

/**
 * Coordinates all call control operations (`place`, `answer`, `reject`, `hangup`, `hold`,
 * `unhold`, `dtmf`, and silent background-audio takeover) while strictly enforcing that
 * optional `ROLE_DIALER` authorization is granted before any call mutation.
 */
class PortalCallController(
    private val platformBridge: CallPlatformBridge,
    val registry: PortalCallRegistry = PortalCallRegistry.shared,
    private val dtmfToneDurationMs: Long = DEFAULT_DTMF_TONE_MS,
    private val dtmfPauseDurationMs: Long = DEFAULT_DTMF_PAUSE_MS,
    private val sleepMs: (Long) -> Unit = { ms -> if (ms > 0L) Thread.sleep(ms) },
) {
    fun isDefaultDialer(): Boolean = platformBridge.isDefaultDialer()

    fun status(shellRunning: Boolean, callAudioReady: Boolean): JSONObject {
        val active = registry.activeCall()
        return JSONObject()
            .put("defaultDialer", platformBridge.isDefaultDialer())
            .put("shellRunning", shellRunning)
            .put("callAudioReady", callAudioReady)
            .put("activeCall", active?.toJson() ?: JSONObject.NULL)
    }

    fun place(to: String, silent: Boolean = true): CallActionResult {
        val trimmed = to.trim()
        if (!PortalCallValidators.isValidPhoneNumber(trimmed)) {
            return CallActionResult.Error(
                httpStatus = 400,
                code = ERR_INVALID_PHONE_NUMBER,
                message = "Phone number must match ^\\+?[0-9*# -]{3,32}$ and include at least 3 dialable digits",
            )
        }
        requireDefaultDialer()?.let { return it }

        val existingActive = registry.activeCall()
        if (existingActive != null) {
            return CallActionResult.Error(
                httpStatus = 409,
                code = ERR_CALL_ALREADY_ACTIVE,
                message = "Another call (${existingActive.callId}) is currently ${existingActive.state}",
            )
        }

        val normalized = PortalCallValidators.normalizePhoneNumber(trimmed)
        val pendingSnapshot = registry.registerPendingOutgoing(trimmed, silent = silent)
        return when (val outcome = platformBridge.placeOutgoingCall(normalized, silent = silent)) {
            PlaceCallOutcome.Initiated -> {
                val latest = registry.getSnapshot(pendingSnapshot.callId) ?: pendingSnapshot
                CallActionResult.Success(latest.toJson())
            }
            is PlaceCallOutcome.Failed -> {
                registry.failPendingOutgoing(pendingSnapshot.callId)
                CallActionResult.Error(
                    httpStatus = outcome.httpStatus,
                    code = outcome.code,
                    message = outcome.message,
                )
            }
        }
    }

    fun answer(callId: String? = null, silent: Boolean? = null): CallActionResult {
        requireDefaultDialer()?.let { return it }
        val (snapshot, handle) = registry.resolveTarget(callId)
            ?: return noActiveCallError(callId)
        if (!snapshot.isActiveOrPending) {
            return CallActionResult.Error(409, ERR_CALL_ALREADY_ENDED, "Call ${snapshot.callId} has already ended")
        }
        val effectiveSilent = silent ?: snapshot.silent
        handle?.answer()
        val bgOk = if (effectiveSilent && handle != null) {
            handle.enterBackgroundAudioProcessing()
        } else {
            snapshot.backgroundAudioActive
        }
        val updated = registry.updateState(
            callId = snapshot.callId,
            newState = CallSnapshot.STATE_ACTIVE,
            silent = effectiveSilent,
            backgroundAudioActive = bgOk,
        ) ?: snapshot
        return CallActionResult.Success(updated.toJson())
    }

    fun reject(callId: String? = null): CallActionResult {
        requireDefaultDialer()?.let { return it }
        val (snapshot, handle) = registry.resolveTarget(callId)
            ?: return noActiveCallError(callId)
        if (snapshot.state == CallSnapshot.STATE_RINGING) {
            handle?.reject()
        } else {
            handle?.disconnect()
        }
        val updated = registry.updateState(
            callId = snapshot.callId,
            newState = CallSnapshot.STATE_ENDED,
            backgroundAudioActive = false,
        ) ?: snapshot
        return CallActionResult.Success(updated.toJson())
    }

    fun hangup(callId: String? = null): CallActionResult {
        requireDefaultDialer()?.let { return it }
        val (snapshot, handle) = registry.resolveTarget(callId)
            ?: return noActiveCallError(callId)
        handle?.disconnect()
        val updated = registry.updateState(
            callId = snapshot.callId,
            newState = CallSnapshot.STATE_ENDED,
            backgroundAudioActive = false,
        ) ?: snapshot
        return CallActionResult.Success(updated.toJson())
    }

    fun hold(callId: String? = null): CallActionResult {
        requireDefaultDialer()?.let { return it }
        val (snapshot, handle) = registry.resolveTarget(callId)
            ?: return noActiveCallError(callId)
        if (!snapshot.isActiveOrPending) {
            return CallActionResult.Error(409, ERR_CALL_ALREADY_ENDED, "Call ${snapshot.callId} has already ended")
        }
        handle?.hold()
        val updated = registry.updateState(
            callId = snapshot.callId,
            newState = CallSnapshot.STATE_HOLDING,
        ) ?: snapshot
        return CallActionResult.Success(updated.toJson())
    }

    fun unhold(callId: String? = null): CallActionResult {
        requireDefaultDialer()?.let { return it }
        val (snapshot, handle) = registry.resolveTarget(callId)
            ?: return noActiveCallError(callId)
        if (!snapshot.isActiveOrPending) {
            return CallActionResult.Error(409, ERR_CALL_ALREADY_ENDED, "Call ${snapshot.callId} has already ended")
        }
        handle?.unhold()
        val updated = registry.updateState(
            callId = snapshot.callId,
            newState = CallSnapshot.STATE_ACTIVE,
        ) ?: snapshot
        return CallActionResult.Success(updated.toJson())
    }

    fun dtmf(digits: String, callId: String? = null): CallActionResult {
        if (!PortalCallValidators.isValidDtmfDigits(digits)) {
            return CallActionResult.Error(
                httpStatus = 400,
                code = ERR_INVALID_DTMF,
                message = "DTMF digits must match ^[0-9*#,]+$",
            )
        }
        requireDefaultDialer()?.let { return it }
        val (snapshot, handle) = registry.resolveTarget(callId)
            ?: return noActiveCallError(callId)
        if (!snapshot.isActiveOrPending) {
            return CallActionResult.Error(409, ERR_CALL_ALREADY_ENDED, "Call ${snapshot.callId} has already ended")
        }
        for (ch in digits) {
            if (ch == ',') {
                sleepMs(dtmfPauseDurationMs)
            } else {
                handle?.playDtmfTone(ch)
                sleepMs(dtmfToneDurationMs)
                handle?.stopDtmfTone()
            }
        }
        return CallActionResult.Success(
            JSONObject()
                .put("callId", snapshot.callId)
                .put("digits", digits)
                .put("sent", true),
        )
    }

    /**
     * Attempts silent background-audio takeover for a call when its `silent` flag is true.
     * Safe to invoke from [PortalInCallService] callbacks; degrades smoothly if reflection fails.
     */
    fun applySilentModeIfEnabled(callId: String): Boolean {
        val (snapshot, handle) = registry.resolveTarget(callId) ?: return false
        if (!snapshot.silent || handle == null || !snapshot.isActiveOrPending) return false
        val entered = handle.enterBackgroundAudioProcessing()
        if (entered && !snapshot.backgroundAudioActive) {
            registry.updateState(callId = callId, backgroundAudioActive = true)
        }
        return entered
    }

    private fun requireDefaultDialer(): CallActionResult.Error? {
        if (platformBridge.isDefaultDialer()) return null
        return CallActionResult.Error(
            httpStatus = 409,
            code = ERR_DEFAULT_DIALER_REQUIRED,
            message = "Default dialer role (ROLE_DIALER) is not enabled for Mobilerun Portal",
        )
    }

    private fun noActiveCallError(callId: String?): CallActionResult.Error =
        CallActionResult.Error(
            httpStatus = 409,
            code = ERR_NO_ACTIVE_CALL,
            message = if (callId.isNullOrBlank()) "No active call" else "Call not found: $callId",
        )

    companion object {
        const val ERR_DEFAULT_DIALER_REQUIRED = "default_dialer_required"
        const val ERR_INVALID_PHONE_NUMBER = "invalid_phone_number"
        const val ERR_INVALID_DTMF = "invalid_dtmf"
        const val ERR_CALL_ALREADY_ACTIVE = "call_already_active"
        const val ERR_CALL_ALREADY_ENDED = "call_already_ended"
        const val ERR_NO_ACTIVE_CALL = "no_active_call"

        private const val DEFAULT_DTMF_TONE_MS = 160L
        private const val DEFAULT_DTMF_PAUSE_MS = 500L
    }
}
