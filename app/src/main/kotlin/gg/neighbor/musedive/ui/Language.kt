// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.ui

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList

object Language {
    private fun prefs(context: Context) = context.getSharedPreferences("language", Context.MODE_PRIVATE)

    fun wrap(context: Context): Context {
        val prefs = prefs(context)
        val tag = prefs.getString("choice", "en") ?: "en"
        if (Build.VERSION.SDK_INT >= 33) {
            // An empty list after the first launch means the owner chose Android's system default.
            if (!prefs.getBoolean("initialized", false)) {
                val manager = context.getSystemService(LocaleManager::class.java)
                if (manager.applicationLocales.isEmpty) manager.applicationLocales = LocaleList.forLanguageTags(tag)
                prefs.edit().putBoolean("initialized", true).apply()
            }
            return context
        }
        return context.createConfigurationContext(Configuration().apply { setLocales(LocaleList.forLanguageTags(tag)) })
    }
}
