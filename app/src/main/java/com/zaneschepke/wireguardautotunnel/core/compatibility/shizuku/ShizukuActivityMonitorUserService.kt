package com.zaneschepke.wireguardautotunnel.core.compatibility.shizuku

import android.os.RemoteException
import android.os.SystemClock
import com.zaneschepke.wireguardautotunnel.core.compatibility.ActivityEventLogParser
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shizuku UserService running as shell/root.
 *
 * This service intentionally uses a passive, filtered WindowManager event-log stream instead of
 * `am monitor`/IActivityController. There is no polling and this process never becomes part of the
 * ActivityManager crash/ANR decision path. The stream wakes only for the small wm_* allow-list in
 * [ActivityEventLogParser]. Accessibility and UsageStats remain fallbacks in the app process.
 */
class ShizukuActivityMonitorUserService : IShizukuActivityMonitor.Stub() {
    @Volatile private var callback: IShizukuActivityCallback? = null
    @Volatile private var process: Process? = null
    private val running = AtomicBoolean(false)
    private val eventParser = ActivityEventLogParser()
    private val executor =
        ThreadPoolExecutor(
            0,
            1,
            15L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ) { runnable ->
            Thread(runnable, "wg-shizuku-activity-events").apply { isDaemon = true }
        }

    override fun setCallback(callback: IShizukuActivityCallback?) {
        this.callback = callback
    }

    override fun startMonitor() {
        if (!running.compareAndSet(false, true)) return
        try {
            executor.execute {
                if (!running.get()) return@execute
                try {
                    eventParser.clear()
                    val localProcess =
                        ProcessBuilder(ActivityEventLogParser.logcatCommandSince())
                            .redirectErrorStream(true)
                            .start()
                    if (!running.get()) {
                        localProcess.destroy()
                        return@execute
                    }
                    process = localProcess

                    // Process creation itself is the readiness proof. Unlike `am monitor`, filtered
                    // logcat has no ready banner and does not register a global system controller.
                    callbackSafely { it.onMonitorReady() }

                    BufferedReader(InputStreamReader(localProcess.inputStream)).use { reader ->
                        while (running.get()) {
                            val line = reader.readLine() ?: break
                            handleLine(line)
                        }
                    }
                    if (running.get()) {
                        callbackSafely { it.onMonitorError("Shizuku activity event stream exited") }
                    }
                } catch (t: Throwable) {
                    if (running.get()) {
                        callbackSafely { it.onMonitorError(t.message ?: t.javaClass.simpleName) }
                    }
                } finally {
                    running.set(false)
                    eventParser.clear()
                    runCatching { process?.destroy() }
                    process = null
                }
            }
        } catch (_: RuntimeException) {
            // A destroyed UserService can reject late work. Restore the state so a future fresh
            // service instance is not left looking as though monitoring is still active.
            running.set(false)
            process = null
        }
    }

    override fun stopMonitor() {
        running.set(false)
        eventParser.clear()
        runCatching { process?.destroy() }
        process = null
    }

    override fun isRunning(): Boolean = running.get()

    override fun destroy() {
        stopMonitor()
        callback = null
        executor.shutdownNow()
        System.exit(0)
    }

    private fun handleLine(rawLine: String) {
        val signal = eventParser.parse(rawLine) ?: return
        callbackSafely {
            it.onActivityEvent(
                signal.event.name,
                signal.packageName,
                SystemClock.elapsedRealtime(),
            )
        }
    }

    private inline fun callbackSafely(block: (IShizukuActivityCallback) -> Unit) {
        val target = callback ?: return
        try {
            block(target)
        } catch (_: RemoteException) {
            dropDeadCallback()
        } catch (_: RuntimeException) {
            dropDeadCallback()
        }
    }

    /** Stop the passive reader immediately if the app-side callback disappears. */
    private fun dropDeadCallback() {
        callback = null
        running.set(false)
        eventParser.clear()
        runCatching { process?.destroy() }
        process = null
    }
}
