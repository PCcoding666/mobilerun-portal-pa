package com.mobilerun.portal.call

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.mobilerun.portal.ui.MainActivity

/**
 * Minimal `ACTION_DIAL` / `tel:` activity declared so Android's `RoleManager.ROLE_DIALER`
 * recognizes Mobilerun Portal as an eligible dialer ONLY when the user explicitly opts in.
 */
class PortalDialerActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val launchMain = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (intent?.data != null) {
                putExtra(EXTRA_DIAL_URI, intent.data.toString())
            }
        }
        startActivity(launchMain)
        finish()
    }

    companion object {
        const val EXTRA_DIAL_URI = "pa_dial_uri"
    }
}
