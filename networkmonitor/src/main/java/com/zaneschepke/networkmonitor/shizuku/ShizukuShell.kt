package com.zaneschepke.networkmonitor.shizuku

import com.zaneschepke.networkmonitor.privilege.PrivilegedShellBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Historical class name retained for persisted WifiDetectionMethod.SHIZUKU compatibility.
 *
 * Commands are now executed by WG Tunnel's embedded Root/ADB privilege transport through
 * [PrivilegedShellBridge]. No separately installed Shizuku manager/service is required.
 */
class ShizukuShell(private val applicationScope: CoroutineScope) {
    interface CommandResultListener {
        fun onCommandResult(output: String, done: Boolean) {}
        fun onCommandError(error: String) {}
    }

    fun command(command: String, listener: CommandResultListener, lineBundle: Int = 50) {
        applicationScope.launch(Dispatchers.IO) {
            val embedded = PrivilegedShellBridge.executor
            if (embedded == null) {
                listener.onCommandError("WG Tunnel embedded privilege service is not ready")
                return@launch
            }
            runCatching { embedded(command) }
                .onSuccess { output ->
                    // Preserve the historical callback contract: a completed command emits one
                    // final result. lineBundle is intentionally retained in the API for binary
                    // compatibility with existing callers, but no extra buffering is needed.
                    @Suppress("UNUSED_VARIABLE") val ignored = lineBundle
                    listener.onCommandResult(output, true)
                }
                .onFailure { error ->
                    listener.onCommandError(error.message ?: "Embedded privileged shell failed")
                }
        }
    }

    suspend fun singleResponseCommand(command: String): String =
        suspendCancellableCoroutine { continuation ->
            command(
                command,
                object : CommandResultListener {
                    override fun onCommandResult(output: String, done: Boolean) {
                        if (done && continuation.isActive) {
                            continuation.resumeWith(Result.success(output))
                        }
                    }

                    override fun onCommandError(error: String) {
                        if (continuation.isActive) {
                            continuation.resumeWith(Result.failure(Exception(error)))
                        }
                    }
                },
            )
        }
}
