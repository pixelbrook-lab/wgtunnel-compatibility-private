package com.zaneschepke.wireguardautotunnel.util

import android.app.ActivityManager
import android.content.Context
import timber.log.Timber

object RecentsVisibilityHelper {
    fun apply(context: Context, exclude: Boolean) {
        runCatching { context.getSystemService(ActivityManager::class.java)?.appTasks.orEmpty() }
            .onFailure { Timber.w(it, "Could not read app tasks") }
            .getOrDefault(emptyList())
            .forEach { task ->
                runCatching { task.setExcludeFromRecents(exclude) }
                    .onFailure { Timber.w(it, "Could not change recents visibility") }
            }
    }
}
