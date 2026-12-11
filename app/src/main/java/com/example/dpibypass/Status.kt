package com.example.dpibypass

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

enum class State { OFF, SEARCHING, ON, STOPPING, ERROR }

/** Общее состояние сервиса для экрана. Сервис и экран живут в одном процессе. */
object Status {
    @Volatile
    var state: State = State.OFF
        private set

    @Volatile
    var detail: String = ""
        private set

    /** Набор приложений, с которым запущен туннель (пусто = все приложения). */
    @Volatile
    var applied: Set<String> = emptySet()

    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    fun set(s: State, d: String = "") {
        state = s
        detail = d
        for (l in listeners) l()
    }
}

/** Записывает причину сбоя в файл, чтобы при следующем запуске показать её на экране. */
object CrashLog {
    private var installed = false

    @Synchronized
    fun install(ctx: Context) {
        if (installed) return
        installed = true
        val file = File(ctx.filesDir, "crash.txt")
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                file.writeText(Log.getStackTraceString(e))
            } catch (x: Throwable) {
                // записать не удалось, ничего не поделать
            }
            prev?.uncaughtException(t, e)
        }
    }

    /** Возвращает текст прошлого сбоя (первые строки) и удаляет файл. */
    fun take(ctx: Context): String? {
        val file = File(ctx.filesDir, "crash.txt")
        if (!file.exists()) return null
        val text = try {
            file.readText().lines().take(14).joinToString("\n")
        } catch (x: Throwable) {
            null
        }
        file.delete()
        return text
    }
}
