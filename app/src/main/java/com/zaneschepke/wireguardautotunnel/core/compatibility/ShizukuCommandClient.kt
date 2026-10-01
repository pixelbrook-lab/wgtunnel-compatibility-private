package com.zaneschepke.wireguardautotunnel.core.compatibility

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import com.zaneschepke.wireguardautotunnel.core.compatibility.shizuku.IPrivilegeCommands
import com.zaneschepke.wireguardautotunnel.core.compatibility.shizuku.PrivilegeCommandsUserService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import rikka.shizuku.Shizuku
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object ShizukuCommandClient {
    data class Result(val stdout: String, val exitCode: Int)
    private val mutex = Mutex()
    fun authorized(): Boolean = runCatching {
        Shizuku.pingBinder() && !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    suspend fun execute(context: Context, command: String): Result? = mutex.withLock {
        if (!authorized()) return@withLock null
        val args = Shizuku.UserServiceArgs(ComponentName(context.packageName, PrivilegeCommandsUserService::class.java.name))
            .daemon(false).tag("wg_permission_commands").processNameSuffix("permission_commands").version(1)
        var connection: ServiceConnection? = null
        try {
            withTimeout(15000) {
                val service = withContext(Dispatchers.Main.immediate) {
                    suspendCancellableCoroutine<IPrivilegeCommands> { continuation ->
                        val callback = object : ServiceConnection {
                            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                                if (!continuation.isActive) return
                                if (binder == null || !binder.pingBinder()) {
                                    continuation.resumeWithException(IllegalStateException("Shizuku command service unavailable"))
                                } else continuation.resume(IPrivilegeCommands.Stub.asInterface(binder))
                            }
                            override fun onServiceDisconnected(name: ComponentName?) {
                                if (continuation.isActive) continuation.resumeWithException(IllegalStateException("Shizuku disconnected"))
                            }
                        }
                        connection = callback
                        try { Shizuku.bindUserService(args, callback) }
                        catch (e: Exception) { if (continuation.isActive) continuation.resumeWithException(e) }
                    }
                }
                withContext(Dispatchers.IO) {
                    val json = JSONObject(service.execute(command))
                    Result(json.optString("stdout"), json.getInt("exitCode"))
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                connection?.let { runCatching { Shizuku.unbindUserService(args, it, true) } }
            }
        }
    }
}
