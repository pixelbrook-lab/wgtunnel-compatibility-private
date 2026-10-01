package com.zaneschepke.wireguardautotunnel.core.compatibility.shizuku

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Bound only through an authorized Shizuku client; never an exported Android service. */
@androidx.annotation.Keep
class PrivilegeCommandsUserService : IPrivilegeCommands.Stub() {
    override fun execute(command: String?): String {
        require(!command.isNullOrBlank() && command.length <= 4096)
        val process = ProcessBuilder("/system/bin/sh", "-c", command).redirectErrorStream(true).start()
        val reader = Executors.newSingleThreadExecutor()
        try {
            val output = reader.submit<String> {
                process.inputStream.bufferedReader().use { input ->
                    val result = StringBuilder()
                    val buffer = CharArray(1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (result.length < 32768) result.append(buffer, 0, minOf(count, 32768 - result.length))
                    }
                    result.toString()
                }
            }
            val completed = process.waitFor(10, TimeUnit.SECONDS)
            if (!completed) process.destroyForcibly()
            val text = runCatching { output.get(1, TimeUnit.SECONDS) }.getOrDefault("Command output unavailable")
            return JSONObject().put("exitCode", if (completed) process.exitValue() else 124)
                .put("stdout", text).toString()
        } finally {
            process.destroy()
            reader.shutdownNow()
        }
    }
    override fun destroy() { System.exit(0) }
}
