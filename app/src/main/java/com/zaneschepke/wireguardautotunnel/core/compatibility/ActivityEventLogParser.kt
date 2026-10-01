package com.zaneschepke.wireguardautotunnel.core.compatibility

import java.util.Locale

/**
 * Allocation-light parser for Android Activity/WindowManager's filtered event-log stream.
 *
 * The monitor process is started with a tiny allow-list of activity tags and `-T <start-time>`, so
 * buffered events from before this monitor instance are never replayed as fresh launches. There is
 * no polling. The task -> package cache lets task-to-front provide an early warm-launch signal when
 * the task has already been observed; a later resume event remains the foreground confirmation.
 */
class ActivityEventLogParser {
    data class Signal(
        val event: Event,
        val packageName: String,
    )

    enum class Event {
        STARTING,
        RESUMING,
    }

    private val taskPackages = object : LinkedHashMap<Int, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, String>?): Boolean = size > 128
    }

    @Synchronized fun parse(rawLine: String): Signal? {
        val tag = detectTag(rawLine) ?: return null
        return when (tag) {
            TAG_WM_CREATE_ACTIVITY, TAG_AM_CREATE_ACTIVITY,
            TAG_WM_NEW_INTENT, TAG_AM_NEW_INTENT -> {
                val packageName = extractComponentPackage(rawLine) ?: return null
                extractTaskId(rawLine, taskIndex = 2)?.let { taskPackages[it] = packageName }
                Signal(Event.STARTING, packageName)
            }

            TAG_WM_RESUME_ACTIVITY, TAG_AM_RESUME_ACTIVITY,
            TAG_WM_RESTART_ACTIVITY, TAG_AM_RESTART_ACTIVITY,
            TAG_WM_RELAUNCH_RESUME_ACTIVITY, TAG_AM_RELAUNCH_RESUME_ACTIVITY -> {
                val packageName = extractComponentPackage(rawLine) ?: return null
                extractTaskId(rawLine, taskIndex = 2)?.let { taskPackages[it] = packageName }
                Signal(Event.RESUMING, packageName)
            }

            TAG_WM_SET_RESUMED_ACTIVITY -> {
                val packageName = extractComponentPackage(rawLine) ?: return null
                Signal(Event.RESUMING, packageName)
            }

            TAG_WM_TASK_TO_FRONT, TAG_AM_TASK_TO_FRONT -> {
                val taskId = extractTaskId(rawLine, taskIndex = 1) ?: return null
                val packageName = taskPackages[taskId] ?: return null
                Signal(Event.STARTING, packageName)
            }

            TAG_WM_TASK_REMOVED -> {
                extractTaskId(rawLine, taskIndex = 0)?.let(taskPackages::remove)
                null
            }

            else -> null
        }
    }

    @Synchronized fun clear() {
        taskPackages.clear()
    }

    private fun detectTag(line: String): String? {
        // Search only the log header, never a component/action/URI inside the event payload.
        val payload = line.indexOf('[')
        if (payload < 0) return null
        val header = line.substring(0, payload)
        return EVENT_TAGS.firstOrNull { tag ->
            val at = header.indexOf(tag)
            at >= 0 && (at == 0 || !header[at - 1].let { it.isLetterOrDigit() || it == '_' }) &&
                (at + tag.length == header.length || !header[at + tag.length].let { it.isLetterOrDigit() || it == '_' })
        }
    }

    /**
     * Component values are emitted before Action/MIME/URI fields for all activity tags consumed;
     * the first slash-delimited token in the payload is therefore the Component Name.
     */
    private fun extractComponentPackage(line: String): String? {
        val payloadStart = line.indexOf('[')
        val payloadEnd = line.lastIndexOf(']')
        if (payloadStart < 0 || payloadEnd <= payloadStart) return null

        val slash = line.indexOf('/', startIndex = payloadStart + 1)
        if (slash < 0 || slash >= payloadEnd) return null

        var start = slash - 1
        while (start > payloadStart) {
            val ch = line[start]
            if (!(ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-')) break
            start--
        }
        start++
        if (start >= slash) return null

        val packageName = line.substring(start, slash)
        if (!looksLikePackageName(packageName)) return null
        return packageName
    }

    private fun extractTaskId(line: String, taskIndex: Int): Int? {
        val payloadStart = line.indexOf('[')
        val payloadEnd = line.lastIndexOf(']')
        if (payloadStart < 0 || payloadEnd <= payloadStart) return null

        var field = 0
        var index = payloadStart + 1
        while (index < payloadEnd) {
            while (index < payloadEnd && line[index].isWhitespace()) index++
            val start = index
            while (index < payloadEnd && line[index] != ',') index++
            if (field == taskIndex) {
                return parseIntRange(line, start, index)
            }
            field++
            if (index < payloadEnd && line[index] == ',') index++
        }
        return null
    }

    /** Parse a small integer field without allocating substring/trim objects on every activity event. */
    private fun parseIntRange(value: String, startInclusive: Int, endExclusive: Int): Int? {
        var start = startInclusive
        var end = endExclusive
        while (start < end && value[start].isWhitespace()) start++
        while (end > start && value[end - 1].isWhitespace()) end--
        if (start >= end) return null

        var index = start
        var negative = false
        when (value[index]) {
            '-' -> {
                negative = true
                index++
            }
            '+' -> index++
        }
        if (index >= end) return null

        var parsed = 0L
        while (index < end) {
            val digit = value[index] - '0'
            if (digit !in 0..9) return null
            parsed = parsed * 10L + digit
            if (parsed > 2_147_483_648L) return null
            index++
        }
        val signed = if (negative) -parsed else parsed
        if (signed < Int.MIN_VALUE.toLong() || signed > Int.MAX_VALUE.toLong()) return null
        return signed.toInt()
    }

    private fun looksLikePackageName(value: String): Boolean =
        value.length >= 3 &&
            value.indexOf('.') > 0 &&
            value.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }

    companion object {
        const val TAG_WM_CREATE_ACTIVITY = "wm_create_activity"
        const val TAG_WM_NEW_INTENT = "wm_new_intent"
        const val TAG_WM_RESTART_ACTIVITY = "wm_restart_activity"
        const val TAG_WM_RESUME_ACTIVITY = "wm_resume_activity"
        const val TAG_WM_RELAUNCH_RESUME_ACTIVITY = "wm_relaunch_resume_activity"
        const val TAG_WM_SET_RESUMED_ACTIVITY = "wm_set_resumed_activity"
        const val TAG_WM_TASK_TO_FRONT = "wm_task_to_front"
        const val TAG_WM_TASK_REMOVED = "wm_task_removed"

        // Legacy ActivityManager names keep the passive path usable on older Android releases.
        const val TAG_AM_CREATE_ACTIVITY = "am_create_activity"
        const val TAG_AM_NEW_INTENT = "am_new_intent"
        const val TAG_AM_RESTART_ACTIVITY = "am_restart_activity"
        const val TAG_AM_RESUME_ACTIVITY = "am_resume_activity"
        const val TAG_AM_RELAUNCH_RESUME_ACTIVITY = "am_relaunch_resume_activity"
        const val TAG_AM_TASK_TO_FRONT = "am_task_to_front"

        val EVENT_TAGS =
            listOf(
                TAG_WM_CREATE_ACTIVITY,
                TAG_WM_NEW_INTENT,
                TAG_WM_RESTART_ACTIVITY,
                TAG_WM_RESUME_ACTIVITY,
                TAG_WM_RELAUNCH_RESUME_ACTIVITY,
                TAG_WM_SET_RESUMED_ACTIVITY,
                TAG_WM_TASK_TO_FRONT,
                TAG_WM_TASK_REMOVED,
                TAG_AM_CREATE_ACTIVITY,
                TAG_AM_NEW_INTENT,
                TAG_AM_RESTART_ACTIVITY,
                TAG_AM_RESUME_ACTIVITY,
                TAG_AM_RELAUNCH_RESUME_ACTIVITY,
                TAG_AM_TASK_TO_FRONT,
            )

        /** Build a blocking filtered logcat that starts at [startWallTimeMs], never at old backlog. */
        fun logcatCommandSince(startWallTimeMs: Long = System.currentTimeMillis()): List<String> =
            buildList {
                add("/system/bin/logcat")
                add("-b")
                add("events")
                add("-v")
                add("tag")
                add("-T")
                add(formatLogcatStartTime(startWallTimeMs))
                add("-s")
                addAll(EVENT_TAGS)
            }

        fun logcatShellCommandSince(startWallTimeMs: Long = System.currentTimeMillis()): String =
            logcatCommandSince(startWallTimeMs).joinToString(" ")

        private fun formatLogcatStartTime(wallTimeMs: Long): String {
            val safe = wallTimeMs.coerceAtLeast(0L)
            val seconds = safe / 1000L
            val millis = safe % 1000L
            return String.format(Locale.US, "%d.%03d", seconds, millis)
        }
    }
}
