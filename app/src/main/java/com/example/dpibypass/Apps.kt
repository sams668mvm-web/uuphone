package com.example.dpibypass

import android.content.Context
import android.content.Intent

/** Выбор приложений, трафик которых идёт через обход. */
object Apps {
    private const val PREFS = "bypass"
    private const val KEY = "apps"

    // Что отмечено по умолчанию, если пользователь ещё ничего не выбирал
    private val DEFAULTS = listOf(
        "com.google.android.youtube",
        "com.google.android.apps.youtube.music",
        "com.discord"
    )

    /** Приложение: название и имя пакета. */
    data class App(val label: String, val pkg: String)

    /** Выбранные пакеты. Пустой набор означает «все приложения». */
    fun selected(ctx: Context): Set<String> {
        val saved = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY, null)
        if (saved != null) return HashSet(saved)
        val installed = launchable(ctx).map { it.pkg }.toSet()
        return DEFAULTS.filter { it in installed }.toSet()
    }

    fun save(ctx: Context, set: Set<String>) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet(KEY, HashSet(set)).apply()
    }

    /** Приложения с иконкой в списке запуска, кроме самого себя. */
    fun launchable(ctx: Context): List<App> {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .map { App(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .filter { it.pkg != ctx.packageName }
            .distinctBy { it.pkg }
            .sortedBy { it.label.lowercase() }
    }
}
