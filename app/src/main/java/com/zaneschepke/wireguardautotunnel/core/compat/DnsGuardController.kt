package com.zaneschepke.wireguardautotunnel.core.compat

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

data class DnsGuardStatus(
    val probed: Boolean = false,
    val rootUnavailable: Boolean = false,
    val installed: Boolean = false,
    val version: String = "",
    val running: Boolean = false,
    val disabledOnBoot: Boolean = false,
    val active: Boolean = false,
    val wgIface: String = "",
    val upstreamDns: String = "",
    val managedUidRanges: Int = 0,
    val tunneledQueries: Long = 0L,
    val failClosedQueries: Long = 0L,
    val errors: Long = 0L,
    val failClosed: Boolean = true,
    val blockDohBypass: Boolean = true,
    val busy: Boolean = false,
    val actionFailed: Boolean = false,
)

internal object DnsGuardParser {
    const val MODULE_DIR = "/data/adb/modules/wg_dns_guard"
    const val DATA_DIR = "/data/adb/wg-dns-guard"
    const val PID_FILE = "$DATA_DIR/daemon.pid"
    const val STATUS_FILE = "$DATA_DIR/status.json"
    const val CONFIG_FILE = "$DATA_DIR/config.conf"
    const val DISABLE_FILE = "$MODULE_DIR/disable"

    const val MARKER_PROP = "__WGDNS_PROP__"
    const val MARKER_DISABLED = "__WGDNS_DISABLED__"
    const val MARKER_ALIVE = "__WGDNS_ALIVE__"
    const val MARKER_STATUS = "__WGDNS_STATUS__"
    const val MARKER_CONF = "__WGDNS_CONF__"

    val probeScript: String =
        """
        echo "$MARKER_PROP"
        if [ -f "$MODULE_DIR/module.prop" ]; then cat "$MODULE_DIR/module.prop"; fi
        echo "$MARKER_DISABLED"
        if [ -f "$DISABLE_FILE" ]; then echo "1"; else echo "0"; fi
        echo "$MARKER_ALIVE"
        ALIVE=0
        if [ -f "$PID_FILE" ]; then
            P=$(cat "$PID_FILE" 2>/dev/null)
            if [ -n "${'$'}P" ] && kill -0 "${'$'}P" 2>/dev/null; then
                CMD=$(tr '\0' ' ' < "/proc/${'$'}P/cmdline" 2>/dev/null)
                case "${'$'}CMD" in
                    *wg-dnsproxyd*) ALIVE=1 ;;
                esac
            fi
        fi
        if [ "${'$'}ALIVE" -eq 0 ] && pidof wg-dnsproxyd >/dev/null 2>&1; then
            ALIVE=1
        fi
        echo "${'$'}ALIVE"
        echo "$MARKER_STATUS"
        if [ -f "$STATUS_FILE" ]; then cat "$STATUS_FILE"; fi
        echo "$MARKER_CONF"
        if [ -f "$CONFIG_FILE" ]; then cat "$CONFIG_FILE"; fi
        """
            .trimIndent()

    val stopScript: String =
        """
        set -e
        if [ -d "$MODULE_DIR" ]; then touch "$DISABLE_FILE"; fi
        if [ -f "$PID_FILE" ]; then
            P=$(cat "$PID_FILE" 2>/dev/null || true)
            if [ -n "${'$'}P" ] && kill -0 "${'$'}P" 2>/dev/null; then
                kill -TERM "${'$'}P" 2>/dev/null || true
            fi
        fi
        for P in $(pidof wg-dnsproxyd 2>/dev/null || true); do
            kill -TERM "${'$'}P" 2>/dev/null || true
        done
        i=0
        while [ "${'$'}i" -lt 15 ] && pidof wg-dnsproxyd >/dev/null 2>&1; do
            sleep 0.1
            i=$((i + 1))
        done
        if [ -S /dev/socket/.wgdns_priv/dnsproxyd_orig ] && ! pidof wg-dnsproxyd >/dev/null 2>&1; then
            rm -f /dev/socket/.wgdns_stage
            ln /dev/socket/.wgdns_priv/dnsproxyd_orig /dev/socket/.wgdns_stage 2>/dev/null && \
                mv -f /dev/socket/.wgdns_stage /dev/socket/dnsproxyd 2>/dev/null || true
        fi
        """
            .trimIndent()

    val startScript: String =
        """
        set -e
        test -f "$MODULE_DIR/service.sh"
        rm -f "$DISABLE_FILE"
        if [ -f "$PID_FILE" ]; then
            P=$(cat "$PID_FILE" 2>/dev/null || true)
            if [ -n "${'$'}P" ] && kill -0 "${'$'}P" 2>/dev/null; then
                kill -TERM "${'$'}P" 2>/dev/null || true
            fi
        fi
        for P in $(pidof wg-dnsproxyd 2>/dev/null || true); do
            kill -TERM "${'$'}P" 2>/dev/null || true
        done
        i=0
        while [ "${'$'}i" -lt 15 ] && pidof wg-dnsproxyd >/dev/null 2>&1; do
            sleep 0.1
            i=$((i + 1))
        done
        if command -v setsid >/dev/null 2>&1; then
            setsid sh "$MODULE_DIR/service.sh" </dev/null >/dev/null 2>&1 &
        else
            sh "$MODULE_DIR/service.sh" </dev/null >/dev/null 2>&1 &
        fi
        """
            .trimIndent()

    val readConfigScript: String =
        """
        if [ -f "$CONFIG_FILE" ]; then
            cat "$CONFIG_FILE"
        elif [ -f "$MODULE_DIR/config.conf.example" ]; then
            cat "$MODULE_DIR/config.conf.example"
        fi
        """
            .trimIndent()

    val writeConfigScript: String =
        """
        set -e
        mkdir -p "$DATA_DIR"
        chmod 700 "$DATA_DIR"
        cat > "$CONFIG_FILE.tmp"
        chmod 600 "$CONFIG_FILE.tmp"
        mv -f "$CONFIG_FILE.tmp" "$CONFIG_FILE"
        """
            .trimIndent()

    fun parseProbeOutput(stdout: String): DnsGuardStatus {
        val sections = splitSections(stdout)
        val propLines = sections[MARKER_PROP].orEmpty().lines()
        var hasId = false
        var version = ""
        for (raw in propLines) {
            val line = raw.trim()
            if (line.startsWith("id=")) {
                hasId = line.substringAfter('=').trim() == "wg_dns_guard"
            } else if (line.startsWith("version=")) {
                version = line.substringAfter('=').trim()
            }
        }
        if (!hasId) {
            return DnsGuardStatus(probed = true, installed = false)
        }

        val disabled = sections[MARKER_DISABLED].orEmpty().trim() == "1"
        val alive = sections[MARKER_ALIVE].orEmpty().trim() == "1"

        var active = false
        var wgIface = ""
        var upstreamDns = ""
        var managedUidRanges = 0
        var tunneledQueries = 0L
        var failClosedQueries = 0L
        var errors = 0L
        var statusFailClosed: Boolean? = null

        val statusRaw = sections[MARKER_STATUS].orEmpty().trim()
        if (statusRaw.startsWith("{")) {
            runCatching {
                val obj = Json.parseToJsonElement(statusRaw).jsonObject
                active = obj["active"]?.jsonPrimitive?.booleanOrNull ?: false
                wgIface = obj["wg_iface"]?.jsonPrimitive?.contentOrNull.orEmpty()
                upstreamDns = obj["upstream_dns"]?.jsonPrimitive?.contentOrNull.orEmpty()
                managedUidRanges = obj["managed_uid_ranges"]?.jsonPrimitive?.intOrNull ?: 0
                tunneledQueries = obj["tunneled_queries"]?.jsonPrimitive?.longOrNull ?: 0L
                failClosedQueries = obj["fail_closed_queries"]?.jsonPrimitive?.longOrNull ?: 0L
                errors = obj["errors"]?.jsonPrimitive?.longOrNull ?: 0L
                statusFailClosed = obj["fail_closed"]?.jsonPrimitive?.booleanOrNull
            }
        }

        var failClosed = statusFailClosed ?: true
        var blockDohBypass = true
        for (raw in sections[MARKER_CONF].orEmpty().lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            when (key) {
                "FAIL_CLOSED" -> failClosed = parseBoolInt(value, failClosed)
                "BLOCK_DOH_BYPASS" -> blockDohBypass = parseBoolInt(value, blockDohBypass)
            }
        }

        return DnsGuardStatus(
            probed = true,
            installed = true,
            version = version,
            running = alive,
            disabledOnBoot = disabled,
            active = alive && active,
            wgIface = wgIface,
            upstreamDns = upstreamDns,
            managedUidRanges = managedUidRanges,
            tunneledQueries = tunneledQueries,
            failClosedQueries = failClosedQueries,
            errors = errors,
            failClosed = failClosed,
            blockDohBypass = blockDohBypass,
        )
    }

    fun updateConfigContent(
        existing: String,
        failClosed: Boolean,
        blockDohBypass: Boolean,
    ): String {
        val fcVal = if (failClosed) "1" else "0"
        val dohVal = if (blockDohBypass) "1" else "0"
        var wroteFc = false
        var wroteDoh = false
        val out = mutableListOf<String>()
        val sourceLines =
            if (existing.isBlank()) {
                listOf(
                    "# WG Kernel Split-DNS Guard configuration",
                    "FAIL_CLOSED=$fcVal",
                    "BLOCK_DOH_BYPASS=$dohVal",
                    "POLL_SEC=2",
                    "DNS_TIMEOUT_MS=2500",
                    "DEBUG_LOG=0",
                )
            } else {
                existing.replace("\r\n", "\n").trimEnd('\n').split('\n')
            }

        for (line in sourceLines) {
            val trimmed = line.trim()
            when {
                !trimmed.startsWith("#") && trimmed.startsWith("FAIL_CLOSED=") -> {
                    out += "FAIL_CLOSED=$fcVal"
                    wroteFc = true
                }
                !trimmed.startsWith("#") && trimmed.startsWith("BLOCK_DOH_BYPASS=") -> {
                    out += "BLOCK_DOH_BYPASS=$dohVal"
                    wroteDoh = true
                }
                else -> out += line
            }
        }
        if (!wroteFc) out += "FAIL_CLOSED=$fcVal"
        if (!wroteDoh) out += "BLOCK_DOH_BYPASS=$dohVal"
        return out.joinToString("\n") + "\n"
    }

    private fun parseBoolInt(raw: String, defaultValue: Boolean): Boolean =
        when (raw.lowercase()) {
            "1",
            "true",
            "yes",
            "on" -> true
            "0",
            "false",
            "no",
            "off" -> false
            else -> defaultValue
        }

    private fun splitSections(stdout: String): Map<String, String> {
        val markers = setOf(MARKER_PROP, MARKER_DISABLED, MARKER_ALIVE, MARKER_STATUS, MARKER_CONF)
        val result = linkedMapOf<String, StringBuilder>()
        var current: String? = null
        for (line in stdout.replace("\r\n", "\n").split('\n')) {
            val key = line.trim()
            if (key in markers) {
                current = key
                result.putIfAbsent(key, StringBuilder())
            } else if (current != null) {
                val sb = result.getValue(current)
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(line)
            }
        }
        return result.mapValues { it.value.toString() }
    }
}

internal class DnsGuardController(
    private val runRoot: (command: String, stdin: String?) -> Pair<Boolean, String>,
) {
    private val mutex = Mutex()
    private val _status = MutableStateFlow(DnsGuardStatus())
    val status: StateFlow<DnsGuardStatus> = _status.asStateFlow()

    suspend fun refresh(): DnsGuardStatus = mutex.withLock {
        withContext(Dispatchers.IO) { probeLocked(actionFailed = false) }
    }

    suspend fun setRunning(enable: Boolean): DnsGuardStatus = mutex.withLock {
        withContext(Dispatchers.IO) {
            _status.value = _status.value.copy(busy = true, actionFailed = false)
            val script = if (enable) DnsGuardParser.startScript else DnsGuardParser.stopScript
            val (ok, _) = runRoot("sh -s", script)
            if (!ok) {
                return@withContext probeLocked(actionFailed = true)
            }
            val next =
                pollUntil(maxAttempts = if (enable) 8 else 4, stepMs = 350L) { state ->
                    !state.installed || state.running == enable
                }
            if (next.installed && next.running != enable) {
                next.copy(actionFailed = true).also { _status.value = it }
            } else {
                next
            }
        }
    }

    suspend fun updateConfig(failClosed: Boolean, blockDohBypass: Boolean): DnsGuardStatus =
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val wasRunning = _status.value.running
                _status.value = _status.value.copy(busy = true, actionFailed = false)
                val (readOk, existing) = runRoot("sh -s", DnsGuardParser.readConfigScript)
                if (!readOk) {
                    return@withContext probeLocked(actionFailed = true)
                }
                val updated =
                    DnsGuardParser.updateConfigContent(existing, failClosed, blockDohBypass)
                val (writeOk, _) = runRoot(DnsGuardParser.writeConfigScript, updated)
                if (!writeOk) {
                    return@withContext probeLocked(actionFailed = true)
                }
                if (wasRunning) {
                    val (startOk, _) = runRoot("sh -s", DnsGuardParser.startScript)
                    if (!startOk) {
                        return@withContext probeLocked(actionFailed = true)
                    }
                    val next =
                        pollUntil(maxAttempts = 8, stepMs = 350L) { state ->
                            state.running &&
                                state.failClosed == failClosed &&
                                state.blockDohBypass == blockDohBypass
                        }
                    if (
                        !next.running ||
                            next.failClosed != failClosed ||
                            next.blockDohBypass != blockDohBypass
                    ) {
                        return@withContext next.copy(actionFailed = true).also {
                            _status.value = it
                        }
                    }
                    return@withContext next
                }
                probeLocked(actionFailed = false)
            }
        }

    private suspend fun pollUntil(
        maxAttempts: Int,
        stepMs: Long,
        ready: (DnsGuardStatus) -> Boolean,
    ): DnsGuardStatus {
        var latest = probeLocked(actionFailed = false)
        var attempt = 1
        while (attempt < maxAttempts && !ready(latest)) {
            delay(stepMs)
            latest = probeLocked(actionFailed = false)
            attempt++
        }
        return latest
    }

    private fun probeLocked(actionFailed: Boolean): DnsGuardStatus {
        val (ok, stdout) = runRoot("sh -s", DnsGuardParser.probeScript)
        val parsed =
            if (!ok) {
                DnsGuardStatus(
                    probed = true,
                    rootUnavailable = true,
                    busy = false,
                    actionFailed = actionFailed,
                )
            } else {
                DnsGuardParser.parseProbeOutput(stdout)
                    .copy(busy = false, actionFailed = actionFailed)
            }
        _status.value = parsed
        return parsed
    }
}
