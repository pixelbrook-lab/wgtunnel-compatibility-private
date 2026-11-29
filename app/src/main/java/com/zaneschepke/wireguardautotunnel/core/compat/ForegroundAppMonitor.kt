package com.zaneschepke.wireguardautotunnel.core.compat

import android.os.ParcelFileDescriptor
import com.wgtunnel.backend.shell.ShellExecutor
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import timber.log.Timber

data class ForegroundObservation(
    val topPackage: String?,
    val isTransientOverlay: Boolean = false,
    val visibleAppPackages: Set<String> = emptySet(),
)

internal enum class ForegroundKind {
    COMPAT,
    HOLD_OVERLAY,
    NORMAL,
}

internal data class ForegroundDecision(
    val kind: ForegroundKind,
    val packages: Set<String> = emptySet(),
)

internal fun classifyForeground(
    observation: ForegroundObservation,
    pausePackages: Set<String>,
    inCall: Boolean,
    overlayPackages: Set<String>,
    launcherPackages: Set<String>,
): ForegroundDecision {
    val top = observation.topPackage
    val launcher = top in launcherPackages
    if (inCall) return ForegroundDecision(ForegroundKind.HOLD_OVERLAY)
    val systemOverlay = top in overlayPackages
    val effectiveTop = top?.takeUnless { systemOverlay }
    val matches =
        (observation.visibleAppPackages + listOfNotNull(effectiveTop)) intersect pausePackages
    if (matches.isNotEmpty()) return ForegroundDecision(ForegroundKind.COMPAT, matches)
    if (top == null || !launcher && (observation.isTransientOverlay || systemOverlay)) {
        return ForegroundDecision(ForegroundKind.HOLD_OVERLAY)
    }
    return ForegroundDecision(ForegroundKind.NORMAL)
}

internal interface ForegroundAppMonitor {
    val changes: Flow<String>

    suspend fun observe(): ForegroundObservation?

    suspend fun available(): Boolean

    suspend fun isPackageProcessAlive(pkg: String): Boolean?

    suspend fun forceStopPackage(pkg: String)
}

internal abstract class ShellForegroundMonitor : ForegroundAppMonitor {
    protected class RunningProcess(val stdout: InputStream, val destroy: () -> Unit)

    protected abstract fun start(command: String): RunningProcess

    override val changes: Flow<String>
        get() =
            lines(
                "exec logcat -b events -T 1 -v brief -s " +
                    "wm_set_resumed_activity am_focused_activity wm_on_top_resumed_gained_called " +
                    "am_on_top_resumed_gained_called 2>/dev/null",
            )

    override suspend fun observe(): ForegroundObservation? =
        output(foregroundCommand)?.let(::parseForeground)

    override suspend fun isPackageProcessAlive(pkg: String): Boolean? {
        if (!packagePattern.matches(pkg)) return false
        return output("pidof $pkg 2>/dev/null; echo DONE")?.let { lines ->
            if ("DONE" !in lines) null else lines.any { pidPattern.matches(it.trim()) }
        }
    }

    override suspend fun forceStopPackage(pkg: String) {
        if (packagePattern.matches(pkg)) output("am force-stop $pkg 2>/dev/null")
    }

    protected suspend fun output(command: String): List<String>? =
        try {
            withTimeoutOrNull(2_000) { lines(command).toList() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.d(error, "Compatibility monitor command failed")
            null
        }

    private fun lines(command: String): Flow<String> = callbackFlow {
        val running = AtomicReference<RunningProcess?>()
        val reader =
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val process = start(command)
                    running.set(process)
                    try {
                        if (!isActive) return@launch
                        process.stdout.bufferedReader().useLines { lines ->
                            for (line in lines) {
                                send(line)
                            }
                        }
                    } finally {
                        running.getAndSet(null)?.destroy?.invoke()
                    }
                    close()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    close(error)
                }
            }
        awaitClose {
            running.getAndSet(null)?.let { process ->
                // Destroy before cancelling the blocking read. Cleanup is isolated from the UI.
                CoroutineScope(Dispatchers.IO).launch { process.destroy() }
            }
            reader.cancel()
        }
    }

    companion object {
        private val component = Regex("([a-zA-Z][a-zA-Z0-9_.]*)/[a-zA-Z._]")
        private val packagePattern = Regex("[a-zA-Z][a-zA-Z0-9_.]*")
        private val pidPattern = Regex("[0-9]+(?: +[0-9]+)*")

        private val foregroundCommand =
            """
            dumpsys activity activities 2>/dev/null | awk '
            /topResumedActivity|mResumedActivity|ResumedActivity/ { print }
            /Hist +#[0-9]+: ActivityRecord/ { activity = ${'$'}0 }
            /mVisibleRequested=true mVisible=true|visible=true/ && activity != "" {
              print "VISIBLE " activity; activity = ""
            }'
            dumpsys window displays 2>/dev/null | grep -E 'mCurrentFocus=Window'
            """
                .trimIndent()

        internal fun parseForeground(lines: List<String>): ForegroundObservation {
            val matches = lines.mapNotNull { line ->
                component.find(line)?.groupValues?.get(1)?.let { line.trim() to it }
            }
            val resumed =
                matches.firstOrNull { (line, _) -> line.startsWith("topResumedActivity", true) }
                    ?: matches.firstOrNull { (line, _) -> line.contains("ResumedActivity") }
            val focused = matches.lastOrNull { (line, _) -> line.startsWith("mCurrentFocus") }
            val visible =
                matches
                    .filter { (line, _) ->
                        line.startsWith("VISIBLE ") || line.contains("ResumedActivity")
                    }
                    .mapTo(mutableSetOf()) { it.second }
            val top = focused?.second ?: resumed?.second
            return ForegroundObservation(
                topPackage = top,
                isTransientOverlay = focused != null && focused.second !in visible,
                visibleAppPackages = visible,
            )
        }
    }
}

internal class RootForegroundMonitor : ShellForegroundMonitor() {
    override suspend fun available(): Boolean {
        // Android may keep a cached libsu session after the grant changes. Verify a fresh shell.
        val granted =
            try {
                withTimeoutOrNull(2_000) {
                    runInterruptible(Dispatchers.IO) {
                        ShellExecutor.hasPrivilegedAccess() &&
                            ShellExecutor().run("id").stdout.any(::isRoot)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Timber.d(failure, "Cached root shell unavailable")
                null
            }
        return if (granted == false) {
            // The shell cache may be empty even when the manager already granted this app.
            output("id 2>/dev/null")?.any(::isRoot) == true
        } else granted == true && output("id 2>/dev/null")?.any(::isRoot) == true
    }

    private fun isRoot(line: String) = line.startsWith("uid=0(") || line.startsWith("uid=0 ")

    override fun start(command: String): RunningProcess {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        return RunningProcess(process.inputStream) {
            runCatching { process.destroy() }
            runCatching { process.inputStream.close() }
        }
    }
}

internal class ShizukuForegroundMonitor : ShellForegroundMonitor() {
    override suspend fun available(): Boolean =
        output("id 2>/dev/null")?.any { it.startsWith("uid=2000(") || it.startsWith("uid=0(") } ==
            true

    override fun start(command: String): RunningProcess {
        check(
            Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED,
        )
        val process =
            IShizukuService.Stub.asInterface(Shizuku.getBinder())
                .newProcess(arrayOf("sh", "-c", command), null, null)
        try {
            val input = ParcelFileDescriptor.AutoCloseInputStream(process.inputStream)
            return RunningProcess(input) {
                runCatching { process.destroy() }
                runCatching { input.close() }
            }
        } catch (failure: Exception) {
            runCatching { process.destroy() }
            throw failure
        }
    }
}
