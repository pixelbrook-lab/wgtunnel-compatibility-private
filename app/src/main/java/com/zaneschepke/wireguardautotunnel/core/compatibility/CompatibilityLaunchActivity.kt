package com.zaneschepke.wireguardautotunnel.core.compatibility

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.zaneschepke.wireguardautotunnel.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** A pinned user shortcut. Only packages explicitly enabled in SMART_PAUSE can be launched. */
class CompatibilityLaunchActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            var opened = false
            try {
                val target = intent.getStringExtra(EXTRA_PACKAGE).orEmpty()
                if (PermissionCommandPolicy.validPackage(target) && target != packageName) {
                    val launchIntent = packageManager.getLaunchIntentForPackage(target)
                    if (launchIntent != null) opened = CompatibilityModeManager.launchAfterVpnPause(target) {
                        startActivity(launchIntent)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                opened = false
            } finally {
                if (!opened && !isFinishing) Toast.makeText(this@CompatibilityLaunchActivity,
                    R.string.ux_launch_failed, Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }
    companion object { const val EXTRA_PACKAGE = "compatibility.package" }
}
