package com.zaneschepke.wireguardautotunnel.core.shizukuserver

import android.content.Context
import android.os.Parcel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import rikka.shizuku.Shizuku

object EmbeddedShizuku {
    private val startupMutex = Mutex()
    private const val DESCRIPTOR = "moe.shizuku.server.IShizukuService"
    const val MASK = 6
    const val ALLOWED = 2
    const val DENIED = 4
    fun enabled(context: Context) = context.getSharedPreferences("embedded_shizuku", 0).getBoolean("enabled", false)
    fun setEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences("embedded_shizuku", 0).edit().putBoolean("enabled", value).apply()
    }
    fun isOwn(context: Context): Boolean = runCatching {
        val binder = Shizuku.getBinder() ?: return@runCatching false
        if (!binder.pingBinder()) return@runCatching false
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            if (!binder.transact(20001, data, reply, 0)) return@runCatching false
            reply.readException()
            reply.readString() == context.packageName
        } finally { data.recycle(); reply.recycle() }
    }.getOrDefault(false)

    suspend fun start(context: Context, shell: suspend (String) -> Boolean): String = startupMutex.withLock {
        if (isOwn(context)) return@withLock context.getString(com.zaneschepke.wireguardautotunnel.R.string.embedded_running)
        check(!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) { context.getString(com.zaneschepke.wireguardautotunnel.R.string.embedded_conflict) }
        check(context.applicationInfo.uid / 100000 == 0) { "Start from the primary Android user" }
        val pkg = context.packageName
        check(pkg.matches(Regex("com\\.zaneschepke\\.wireguardautotunnel(?:\\.debug|\\.nightly)?")))
        val apk = quote(context.applicationInfo.sourceDir)
        val lib = quote(context.applicationInfo.nativeLibraryDir)
        val directory = quote("/data/local/tmp/wgtunnel-shizuku-$pkg")
        val command = "mkdir -p $directory && chmod 700 $directory && " +
            "(if [ $(id -u) = 0 ]; then chown 2000:2000 $directory; fi) && " +
            "(CLASSPATH=$apk /system/bin/app_process -Dwgtunnel.manager=$pkg -Dshizuku.library.path=$lib " +
            "/system/bin --nice-name=wgtunnel_shizuku rikka.shizuku.server.ShizukuService " +
            "> $directory/server.log 2>&1 < /dev/null & )"
        check(shell(command)) { context.getString(com.zaneschepke.wireguardautotunnel.R.string.embedded_start_failed) }
        repeat(40) {
            if (isOwn(context)) return@withLock context.getString(com.zaneschepke.wireguardautotunnel.R.string.embedded_running)
            delay(250)
        }
        error(context.getString(com.zaneschepke.wireguardautotunnel.R.string.embedded_start_failed))
    }
    fun stop(context: Context) {
        setEnabled(context, false)
        if (isOwn(context)) Shizuku.exit()
    }
    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
}
