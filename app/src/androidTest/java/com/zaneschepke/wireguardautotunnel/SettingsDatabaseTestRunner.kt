package com.zaneschepke.wireguardautotunnel

import android.app.Application
import android.content.Context
import androidx.test.runner.AndroidJUnitRunner

/** Opt-in database-only runner. UI and native backend checks use the ordinary application. */
class SettingsDatabaseTestRunner : AndroidJUnitRunner() {
    override fun newApplication(
        cl: ClassLoader,
        className: String,
        context: Context,
    ): Application = super.newApplication(cl, Application::class.java.name, context)
}
