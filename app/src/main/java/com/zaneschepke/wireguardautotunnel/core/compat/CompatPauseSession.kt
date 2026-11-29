package com.zaneschepke.wireguardautotunnel.core.compat

import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelMode

internal data class CompatPauseSession(
    val ids: List<Int>,
    val userRevision: Long,
    val mode: TunnelMode,
    val packages: Set<String>,
    val deadline: Long? = null,
    val nextProbeAt: Long = 0,
    val waitingForProcess: Boolean = false,
) {
    fun hold(visiblePackages: Set<String> = packages) =
        copy(
            packages = visiblePackages,
            deadline = null,
            nextProbeAt = 0,
            waitingForProcess = false,
        )

    fun withoutSnapshot(revision: Long) = copy(ids = emptyList(), userRevision = revision)

    fun restorableIds(currentRevision: Long, hasActiveTunnel: Boolean): List<Int> =
        if (currentRevision == userRevision && !hasActiveTunnel) ids else emptyList()

    fun withProcessResult(now: Long, alive: Boolean) =
        copy(
            nextProbeAt = now + 4_000,
            waitingForProcess = alive,
            deadline = deadline.takeUnless { alive },
        )

    fun withResumeDeadline(now: Long, seconds: Int) =
        copy(deadline = deadline ?: now + seconds * 1_000L)

    fun forceStopTargets(
        now: Long,
        foreground: ForegroundKind,
        guards: Map<String, PauseBackgroundGuard>,
    ): Set<String> {
        if (deadline == null || now < deadline || foreground != ForegroundKind.NORMAL)
            return emptySet()
        return packages.filterTo(mutableSetOf()) {
            guards[it] == PauseBackgroundGuard.FORCE_STOP_BEFORE_RESUME
        }
    }
}

// The caller holds the tunnel lock across the gate, snapshot and stop sequence.
internal suspend fun beginCompatPause(
    mode: TunnelMode,
    packages: Set<String>,
    suppressAutoTunnel: () -> Unit,
    activeIds: () -> List<Int>,
    userRevision: () -> Long,
    save: (CompatPauseSession) -> Unit,
    stop: suspend (Int) -> Unit,
) {
    suppressAutoTunnel()
    val session = CompatPauseSession(activeIds(), userRevision(), mode, packages)
    save(session)
    session.ids.forEach { stop(it) }
}
