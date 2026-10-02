package com.zaneschepke.wireguardautotunnel.core.shizukuserver

import android.os.Binder
import android.os.Bundle
import moe.shizuku.api.BinderContainer
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants.USER_SERVICE_ARG_TOKEN
import rikka.shizuku.ShizukuProvider

class EmbeddedShizukuProvider : ShizukuProvider() {
    override fun onCreate(): Boolean {
        disableAutomaticSuiInitialization()
        return super.onCreate()
    }
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != "sendUserService") return super.call(method, arg, extras)
        if (Binder.getCallingUid() != 0 && Binder.getCallingUid() != 2000) return null
        val ctx = context ?: return null
        if (!EmbeddedShizuku.isOwn(ctx) || extras == null) return null
        return runCatching {
            extras.classLoader = BinderContainer::class.java.classLoader
            val token = extras.getString(USER_SERVICE_ARG_TOKEN) ?: return null
            val binder = extras.getParcelable<BinderContainer>(EXTRA)?.binder ?: return null
            Shizuku.attachUserService(binder, Bundle().apply { putString(USER_SERVICE_ARG_TOKEN, token) })
            Bundle().apply { putParcelable(EXTRA, BinderContainer(Shizuku.getBinder())) }
        }.getOrNull()
    }
    private companion object { const val EXTRA = "moe.shizuku.privileged.api.intent.extra.BINDER" }
}
