package com.mobilerun.portal.ui.shell

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.mobilerun.portal.R
import com.mobilerun.portal.call.PortalCallRoleHelper
import com.mobilerun.portal.databinding.CardPaShellAccessBinding
import com.mobilerun.portal.shell.PortalPairingService
import com.mobilerun.portal.shell.PortalShellClient
import com.mobilerun.portal.shell.PortalShellLauncher
import java.util.concurrent.Executors

/**
 * Shared controller for the "PA 免电脑虚拟屏底座（Shell Access）" card displayed in
 * [com.mobilerun.portal.ui.MainActivity] and [com.mobilerun.portal.ui.settings.SettingsActivity].
 */
class PaShellCardController(
    private val activity: AppCompatActivity,
    private val binding: CardPaShellAccessBinding,
) {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "pa-shell-ui").apply { isDaemon = true }
    }
    private var manualExpanded = false
    private var receiverRegistered = false
    private var busy = false
    private var dialerRoleLauncher: ActivityResultLauncher<Intent>? = null

    private val stateChangedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == PortalPairingService.ACTION_SHELL_STATE_CHANGED) {
                refreshStatus()
            }
        }
    }

    fun bind() {
        dialerRoleLauncher = runCatching {
            activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                refreshStatus()
            }
        }.getOrNull()
        binding.btnPaShellWirelessPair.setOnClickListener { startWirelessPairingFlow() }
        binding.btnPaShellRefresh.setOnClickListener { ensureOrRefreshShell() }
        binding.btnPaShellToggleManual.setOnClickListener { toggleManualSection() }
        binding.btnPaShellManualSubmit.setOnClickListener { submitManualPairing() }
        binding.btnPaCallRole.setOnClickListener { handleCallRoleButtonClick() }
        updateManualVisibility()
        refreshCallRoleUi(PortalCallRoleHelper.isDefaultDialer(activity))
    }

    fun onStart() {
        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                activity,
                stateChangedReceiver,
                IntentFilter(PortalPairingService.ACTION_SHELL_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }
    }

    fun onResume() {
        refreshStatus()
    }

    fun onStop() {
        if (receiverRegistered) {
            runCatching { activity.unregisterReceiver(stateChangedReceiver) }
            receiverRegistered = false
        }
    }

    fun onDestroy() {
        executor.shutdownNow()
    }

    fun refreshStatus() {
        if (busy) return
        executor.execute {
            val paired = PortalShellLauncher.isPaired(activity)
            val ping = runCatching { PortalShellClient(activity).ping() }.getOrNull()
            val running = ping != null && ping.optBoolean("ok")
            val vd = ping?.optJSONObject("virtualDisplay")
            val vdActive = vd?.optBoolean("active") == true
            val vdDisplayId = if (vdActive && !vd!!.isNull("displayId")) vd.optInt("displayId") else null
            val defaultDialer = runCatching { PortalCallRoleHelper.isDefaultDialer(activity) }.getOrDefault(false)

            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                refreshCallRoleUi(defaultDialer)
                when {
                    running -> {
                        binding.textPaShellStatus.text = activity.getString(R.string.pa_shell_status_running)
                        binding.textPaShellStatus.setTextColor(
                            ContextCompat.getColor(activity, R.color.mobilerun_success),
                        )
                        val detail = if (vdDisplayId != null) {
                            activity.getString(R.string.pa_shell_detail_vd_active, vdDisplayId)
                        } else {
                            activity.getString(R.string.pa_shell_detail_vd_idle)
                        }
                        showDetail(detail)
                    }
                    paired -> {
                        binding.textPaShellStatus.text = activity.getString(R.string.pa_shell_status_stopped)
                        binding.textPaShellStatus.setTextColor(
                            ContextCompat.getColor(activity, R.color.mobilerun_warning),
                        )
                        showDetail(activity.getString(R.string.pa_shell_detail_paired_stopped))
                    }
                    else -> {
                        binding.textPaShellStatus.text = activity.getString(R.string.pa_shell_status_unpaired)
                        binding.textPaShellStatus.setTextColor(
                            ContextCompat.getColor(activity, R.color.text_gray),
                        )
                        binding.textPaShellDetail.visibility = View.GONE
                    }
                }
            }
        }
    }

    private fun startWirelessPairingFlow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(
                activity,
                activity.getString(R.string.pa_shell_notification_permission_hint),
                Toast.LENGTH_LONG,
            ).show()
        }
        runCatching { PortalPairingService.start(activity) }
            .onFailure { err ->
                Toast.makeText(
                    activity,
                    activity.getString(R.string.pa_shell_pairing_service_failed, err.message ?: err.toString()),
                    Toast.LENGTH_LONG,
                ).show()
            }
        openDeveloperOptions()
    }

    private fun openDeveloperOptions() {
        val devIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        val started = runCatching {
            activity.startActivity(devIntent)
            true
        }.getOrDefault(false)
        if (!started) {
            runCatching { activity.startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
    }

    private fun ensureOrRefreshShell() {
        if (busy) return
        setBusy(true, activity.getString(R.string.pa_shell_status_starting))
        executor.execute {
            val paired = PortalShellLauncher.isPaired(activity)
            val feedback = if (!paired) {
                activity.getString(R.string.pa_shell_toast_need_pair)
            } else {
                when (val result = PortalShellLauncher.ensureRunning(activity)) {
                    PortalShellLauncher.Result.Running -> activity.getString(R.string.pa_shell_toast_running)
                    PortalShellLauncher.Result.PairingRequired -> activity.getString(R.string.pa_shell_toast_need_pair)
                    PortalShellLauncher.Result.NeedsWifi -> activity.getString(R.string.pa_shell_toast_needs_wifi)
                    is PortalShellLauncher.Result.Failed ->
                        activity.getString(R.string.pa_shell_toast_failed, result.reason)
                }
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                setBusy(false, null)
                Toast.makeText(activity, feedback, Toast.LENGTH_LONG).show()
                refreshStatus()
            }
        }
    }

    private fun submitManualPairing() {
        if (busy) return
        val portText = binding.inputPaShellPort.text?.toString()?.trim().orEmpty()
        val codeText = binding.inputPaShellCode.text?.toString()?.trim().orEmpty()
        val port = portText.toIntOrNull()
        if (port == null || port !in 1..65535) {
            binding.inputPaShellPort.error = activity.getString(R.string.pa_shell_manual_port_invalid)
            return
        }
        binding.inputPaShellPort.error = null
        val cleanCode = runCatching { PortalShellLauncher.validatePairingInputs(port, codeText) }
            .getOrElse { err ->
                binding.inputPaShellCode.error = err.message
                return
            }
        binding.inputPaShellCode.error = null

        setBusy(true, activity.getString(R.string.pa_shell_status_pairing))
        executor.execute {
            val feedback = try {
                PortalShellLauncher.pair(activity, port, cleanCode)
                when (val result = PortalShellLauncher.ensureRunning(activity)) {
                    PortalShellLauncher.Result.Running ->
                        activity.getString(R.string.pa_shell_manual_pair_ready)
                    PortalShellLauncher.Result.NeedsWifi ->
                        activity.getString(R.string.pa_shell_toast_needs_wifi)
                    PortalShellLauncher.Result.PairingRequired ->
                        activity.getString(R.string.pa_shell_toast_need_pair)
                    is PortalShellLauncher.Result.Failed ->
                        activity.getString(R.string.pa_shell_toast_failed, result.reason)
                }
            } catch (e: Exception) {
                activity.getString(R.string.pa_shell_manual_pair_failed, e.message ?: e.toString())
            }
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                setBusy(false, null)
                showDetail(feedback)
                Toast.makeText(activity, feedback, Toast.LENGTH_LONG).show()
                refreshStatus()
            }
        }
    }

    private fun toggleManualSection() {
        manualExpanded = !manualExpanded
        updateManualVisibility()
    }

    private fun updateManualVisibility() {
        binding.layoutPaShellManual.visibility = if (manualExpanded) View.VISIBLE else View.GONE
        binding.btnPaShellToggleManual.text = activity.getString(
            if (manualExpanded) R.string.pa_shell_manual_toggle_hide else R.string.pa_shell_manual_toggle_show,
        )
    }

    private fun setBusy(isBusy: Boolean, statusOverride: String?) {
        busy = isBusy
        binding.btnPaShellWirelessPair.isEnabled = !isBusy
        binding.btnPaShellRefresh.isEnabled = !isBusy
        binding.btnPaShellManualSubmit.isEnabled = !isBusy
        if (statusOverride != null) {
            binding.textPaShellStatus.text = statusOverride
        }
    }

    private fun showDetail(text: String) {
        binding.textPaShellDetail.text = text
        binding.textPaShellDetail.visibility = View.VISIBLE
    }

    private fun refreshCallRoleUi(isDefaultDialer: Boolean) {
        if (isDefaultDialer) {
            binding.textPaCallStatus.text = activity.getString(R.string.pa_call_status_enabled)
            binding.textPaCallStatus.setTextColor(
                ContextCompat.getColor(activity, R.color.mobilerun_success),
            )
            binding.btnPaCallRole.text = activity.getString(R.string.pa_call_manage_role_button)
        } else {
            binding.textPaCallStatus.text = activity.getString(R.string.pa_call_status_disabled)
            binding.textPaCallStatus.setTextColor(
                ContextCompat.getColor(activity, R.color.text_gray),
            )
            binding.btnPaCallRole.text = activity.getString(R.string.pa_call_request_role_button)
        }
    }

    private fun handleCallRoleButtonClick() {
        val isDefault = runCatching { PortalCallRoleHelper.isDefaultDialer(activity) }.getOrDefault(false)
        if (isDefault) {
            val manageIntent = Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
            val launched = runCatching {
                activity.startActivity(manageIntent)
                true
            }.getOrDefault(false)
            if (!launched) {
                Toast.makeText(activity, activity.getString(R.string.pa_call_role_unavailable), Toast.LENGTH_LONG).show()
            }
            return
        }
        val intent = PortalCallRoleHelper.createRequestDefaultDialerIntent(activity)
        if (intent == null) {
            Toast.makeText(activity, activity.getString(R.string.pa_call_role_unavailable), Toast.LENGTH_LONG).show()
            return
        }
        val launcher = dialerRoleLauncher
        val launched = runCatching {
            if (launcher != null) {
                launcher.launch(intent)
            } else {
                activity.startActivity(intent)
            }
            true
        }.getOrDefault(false)
        if (!launched) {
            Toast.makeText(activity, activity.getString(R.string.pa_call_role_unavailable), Toast.LENGTH_LONG).show()
        }
    }
}
