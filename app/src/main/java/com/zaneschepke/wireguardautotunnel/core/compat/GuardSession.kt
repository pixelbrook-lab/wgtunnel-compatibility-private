package com.zaneschepke.wireguardautotunnel.core.compat

import android.util.AtomicFile
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class GuardStatus {
    OFF,
    ACTIVE,
    HELD,
    ERROR,
}

internal interface GuardStore {
    fun exists(): Boolean

    fun read(): List<Int>

    fun write(tables: List<Int>)
}

private class AtomicGuardStore(path: File) : GuardStore {
    private val journal = AtomicFile(path)

    override fun exists() = journal.baseFile.exists()

    override fun read(): List<Int> =
        if (!journal.baseFile.exists()) emptyList()
        else
            SelectedAppGuard.parseJournal(
                journal.openRead().bufferedReader().use { it.readLines() },
            )

    override fun write(tables: List<Int>) {
        if (tables.isEmpty()) {
            journal.delete()
            check(!journal.baseFile.exists()) { "Could not clear app guard journal" }
            return
        }
        val output = journal.startWrite()
        try {
            output.write(tables.joinToString("\n", postfix = "\n").toByteArray())
            journal.finishWrite(output)
        } catch (failure: Throwable) {
            journal.failWrite(output)
            throw failure
        }
        check(read() == tables) { "Could not verify app guard journal" }
    }
}

/** Access is serialized by KernelTunnelManager's mutex. No timer or background service. */
internal class GuardSession(
    private val store: GuardStore,
    private val execute: (String) -> Boolean,
) {
    constructor(path: File, execute: (String) -> Boolean) : this(AtomicGuardStore(path), execute)

    private val state = MutableStateFlow(GuardStatus.OFF)
    val status = state.asStateFlow()

    fun hasRecord(): Boolean = store.exists()

    // A persisted journal alone does not prove that rules survived a reboot.
    fun reconcile() {
        if (!hasRecord()) return
        try {
            val tables = store.read()
            when {
                tables.all { execute(SelectedAppGuard.vacant(it)) } -> {
                    store.write(emptyList())
                    state.value = GuardStatus.OFF
                }
                tables.size == 1 && execute(SelectedAppGuard.present(tables.single())) ->
                    state.value = GuardStatus.HELD
                else -> state.value = GuardStatus.ERROR
            }
        } catch (failure: Throwable) {
            state.value = GuardStatus.ERROR
            throw failure
        }
    }

    fun hold() {
        if (hasRecord() && state.value != GuardStatus.ERROR) state.value = GuardStatus.HELD
    }

    fun release() {
        try {
            for (table in store.read()) check(execute(SelectedAppGuard.remove(table))) {
                "Could not remove selected-app protection. Retry disabling it."
            }
            if (hasRecord()) store.write(emptyList())
            state.value = GuardStatus.OFF
        } catch (failure: Throwable) {
            state.value = GuardStatus.ERROR
            throw failure
        }
    }

    fun arm(plan: KernelTunnelRoutePlan) {
        require(SelectedAppGuard.eligible(plan))
        val next = SelectedAppGuard.tableFor(plan.resources)
        try {
            val previous = store.read()
            if (previous == listOf(next) && state.value == GuardStatus.ACTIVE) return
            check(previous.size < 2 && next !in previous) { "Disable and retry app protection" }
            check(execute(SelectedAppGuard.vacant(next))) { "Routing table already in use" }
            // Record before mutation. Keep previous protection through kernel restarts.
            store.write(previous + next)
            try {
                check(execute(SelectedAppGuard.install(plan))) { "Could not protect selected apps" }
            } catch (failure: Throwable) {
                if (execute(SelectedAppGuard.remove(next))) store.write(previous)
                throw failure
            }
            previous.forEach { check(execute(SelectedAppGuard.remove(it))) }
            if (previous.isNotEmpty()) store.write(listOf(next))
            state.value = GuardStatus.ACTIVE
        } catch (failure: Throwable) {
            state.value = GuardStatus.ERROR
            throw failure
        }
    }
}
