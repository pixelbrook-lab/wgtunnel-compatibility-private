package com.zaneschepke.wireguardautotunnel.util.extensions

import java.util.Locale

fun String.abbreviateKey(prefixLength: Int = 6): String {
    val full = this
    return if (full.length > prefixLength * 2 + 3) {
        "${full.take(prefixLength)}...${full.takeLast(prefixLength)}"
    } else {
        full
    }
}

fun String.capitalize(locale: Locale): String {
    return replaceFirstChar { if (it.isLowerCase()) it.titlecase(locale) else it.toString() }
}

// only allow valid Android ports
fun String.isValidAndroidProxyBindAddress(): Boolean {
    // Regex: IPv4 address with mandatory port (1–65535)
    val regex =
        Regex(
            """^((25[0-5]|2[0-4]\d|1\d{2}|[1-9]?\d)\.){3}(25[0-5]|2[0-4]\d|1\d{2}|[1-9]?\d):([1-9]\d{0,4}|[1-5]\d{4}|6[0-5][0-5][0-3][0-5])$"""
        )
    if (!regex.matches(this)) return false

    val port = this.substringAfter(":").toIntOrNull() ?: return false
    return port in 1024..65535
}

fun List<String>.isMatchingToWildcardList(value: String): Boolean {
    var included = false
    for (pattern in this) {
        if (pattern.startsWith("!")) {
            if (pattern.removePrefix("!").transformWildcardsToRegex().matches(value)) return false
        } else if (!included && pattern.transformWildcardsToRegex().matches(value)) {
            included = true
        }
    }
    return included
}

// Network names are glob patterns, not raw regular expressions. Keep a bounded cache so
// repeated network reconciliation does not recompile the same user rules on every event.
private val wildcardRegexCache = object : LinkedHashMap<String, Regex>(128, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Regex>?): Boolean =
        size > 128
}

fun String.transformWildcardsToRegex(): Regex = synchronized(wildcardRegexCache) {
    wildcardRegexCache.getOrPut(this) {
        val expression = StringBuilder()
        val literal = StringBuilder()
        fun flushLiteral() {
            if (literal.isNotEmpty()) {
                expression.append(Regex.escape(literal.toString()))
                literal.setLength(0)
            }
        }
        var index = 0
        while (index < length) {
            when (val char = this[index]) {
                '\\' -> {
                    if (index + 1 < length && this[index + 1] in "*?\\") {
                        literal.append(this[++index])
                    } else {
                        literal.append(char)
                    }
                }
                '*', '?' -> {
                    flushLiteral()
                    expression.append(if (char == '*') ".*" else ".")
                }
                else -> literal.append(char)
            }
            index++
        }
        flushLiteral()
        Regex(expression.toString())
    }
}

fun String.replaceUnescapedChar(charToReplace: String, replacement: String): String {
    val escapedChar = Regex.escape(charToReplace)
    val regex = "(?<!\\\\)(?<!(?<!\\\\)\\\\)($escapedChar)".toRegex()
    return regex.replace(this) { matchResult ->
        if (
            matchResult.range.first == 0 ||
                this[matchResult.range.first - 1] != '\\' ||
                (matchResult.range.first > 1 && this[matchResult.range.first - 2] == '\\')
        ) {
            replacement
        } else {
            matchResult.value
        }
    }
}

fun Iterable<String>.joinAndTrim(): String {
    return this.joinToString(", ").trim()
}

fun String.toTrimmedList(): List<String> {
    return this.split(",").map { it.trim() }.filter { it.isNotEmpty() }
}

inline fun String?.ifNotBlank(block: (String) -> Unit): String? {
    if (!isNullOrBlank()) {
        block(this)
    }
    return this
}

fun String.isTextTooLargeForQr(maxBytes: Int = 1500): Boolean {
    return toByteArray(Charsets.UTF_8).size > maxBytes
}
