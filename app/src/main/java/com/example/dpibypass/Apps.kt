package com.example.dpibypass

import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable

/** Настройки: какие приложения идут через обход и включён ли автоподбор. */
object Apps {
    private const val PREFS = "bypass"
    private const val KEY = "apps"
    private const val KEY_ALL = "all_apps"
    private const val KEY_AUTO = "auto_select"

    // Что отмечено по умолчанию, если пользователь ещё ничего не выбирал
    private val DEFAULTS = listOf(
        "com.google.android.youtube",
        "com.google.android.apps.youtube.music",
        "com.discord"
    )

    /** Приложение: название, имя пакета и иконка (может быть не загружена). */
    data class App(val label: String, val pkg: String, var icon: Drawable? = null)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun autoSelect(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_AUTO, true)

    fun setAutoSelect(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_AUTO, v).apply()
    }

    /** Режим «обход для всех приложений». Раньше он обозначался пустым списком. */
    fun allApps(ctx: Context): Boolean {
        val p = prefs(ctx)
        if (p.contains(KEY_ALL)) return p.getBoolean(KEY_ALL, false)
        val saved = p.getStringSet(KEY, null)
        return saved != null && saved.isEmpty()
    }

    fun setAllApps(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ALL, v).apply()
    }

    /** Отмеченные пакеты (для списка в настройках), независимо от режима «все». */
    fun chosen(ctx: Context): Set<String> {
        val saved = prefs(ctx).getStringSet(KEY, null)
        if (saved != null) return HashSet(saved)
        val installed = launchable(ctx, false).map { it.pkg }.toSet()
        return DEFAULTS.filter { it in installed }.toSet()
    }

    /** Пакеты для туннеля. Пустой набор означает «все приложения». */
    fun selected(ctx: Context): Set<String> = if (allApps(ctx)) emptySet() else chosen(ctx)

    /** true, если режим «выбранные», а выбрано ноль приложений. */
    fun needsChoice(ctx: Context): Boolean = !allApps(ctx) && chosen(ctx).isEmpty()

    fun save(ctx: Context, set: Set<String>) {
        prefs(ctx).edit().putStringSet(KEY, HashSet(set)).apply()
    }

    /** Приложения с иконкой в списке запуска, кроме самого себя. */
    fun launchable(ctx: Context, icons: Boolean = false): List<App> {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, 0)
            .filter { it.activityInfo.packageName != ctx.packageName }
            .distinctBy { it.activityInfo.packageName }
            .map { App(it.loadLabel(pm).toString(), it.activityInfo.packageName, if (icons) it.loadIcon(pm) else null) }
            .sortedBy { it.label.lowercase() }
    }
}
