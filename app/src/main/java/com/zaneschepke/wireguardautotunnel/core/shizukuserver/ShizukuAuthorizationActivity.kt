package com.zaneschepke.wireguardautotunnel.core.shizukuserver

import android.os.Bundle
import android.content.pm.ApplicationInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.zaneschepke.wireguardautotunnel.R
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants

/** Exported only to INTERACT_ACROSS_USERS_FULL (shell/root), never arbitrary client intents. */
class ShizukuAuthorizationActivity : ComponentActivity() {
    private var replied = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uid = intent.getIntExtra("uid", -1)
        val pid = intent.getIntExtra("pid", -1)
        val code = intent.getIntExtra("requestCode", -1)
        val app = intent.getParcelableExtra<ApplicationInfo>("applicationInfo")
        if (!EmbeddedShizuku.isOwn(this) || uid < 0 || pid <= 0 || app == null || app.uid != uid ||
            packageManager.getPackagesForUid(uid)?.contains(app.packageName) != true ||
            packageManager.getApplicationInfo(app.packageName, 0).uid != uid) { finish(); return }
        setContent {
            MaterialTheme {
                AlertDialog(onDismissRequest = { answer(uid, pid, code, false, true) },
                    title = { Text(getString(R.string.embedded_request_title)) },
                    text = { Text(getString(R.string.embedded_request_text, app.loadLabel(packageManager), app.packageName, uid)) },
                    confirmButton = { TextButton(onClick = { answer(uid, pid, code, true, false) }) { Text(getString(R.string.embedded_allow)) } },
                    dismissButton = {
                        TextButton(onClick = { answer(uid, pid, code, true, true) }) { Text(getString(R.string.embedded_once)) }
                        TextButton(onClick = { answer(uid, pid, code, false, false) }) { Text(getString(R.string.embedded_deny)) }
                    })
            }
        }
    }
    private fun answer(uid: Int, pid: Int, code: Int, allow: Boolean, once: Boolean) {
        if (replied) return
        replied = true
        if (EmbeddedShizuku.isOwn(this)) runCatching {
            Shizuku.dispatchPermissionConfirmationResult(uid, pid, code, Bundle().apply {
                putBoolean(ShizukuApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED, allow)
                putBoolean(ShizukuApiConstants.REQUEST_PERMISSION_REPLY_IS_ONETIME, once)
            })
        }
        finish()
    }
}
