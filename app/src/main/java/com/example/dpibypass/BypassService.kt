package com.example.dpibypass

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import hev.htproxy.TProxyService
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL

/**
 * Схема работы:
 *   приложения ТВ -> tun (VpnService) -> hev-socks5-tunnel -> tpws (SOCKS5, 127.0.0.1) -> интернет
 *
 * Свой процесс приложения (а значит и tpws) в VPN не попадает: он либо не в списке разрешённых, либо исключён через addDisallowedApplication,
 * поэтому исходящие соединения tpws не зацикливаются обратно в tun.
 */
class BypassService : VpnService() {

    companion object {
        const val ACTION_START = "com.example.dpibypass.START"
        const val ACTION_STOP = "com.example.dpibypass.STOP"
        const val ACTION_NEXT = "com.example.dpibypass.NEXT"

        private const val TAG = "DpiBypass"
        private const val CHANNEL = "bypass"
        private const val NOTIF_ID = 1
        private const val WATCHDOG_MS = 30_000L
        private const val NET_DEBOUNCE_MS = 4_000L

        // Для выбора стратегии важно, чтобы открывались и сайт, и видеосервер YouTube.
        // Подходит любой HTTP-ответ: нам важно, что TLS-соединение вообще установилось.
        private val CHECK_URLS = listOf(
            "https://www.youtube.com/generate_204",
            "https://redirector.googlevideo.com/generate_204",
            "https://youtubei.googleapis.com/generate_204"
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var stopFlag = false
    @Volatile private var nextRequested = false
    @Volatile private var fatalError: String? = null
    @Volatile private var worker: Thread? = null

    private var tpws: Process? = null
    private var front: SocksFront? = null
    private val tpwsTail = java.util.ArrayDeque<String>()
    private var tun: ParcelFileDescriptor? = null
    private var tunnelUp = false
    private var lastLaunchError = ""

    // Смена сети (Wi-Fi <-> мобильная, другая точка): повод перепроверить способ обхода
    @Volatile private var netChangedAt = 0L
    @Volatile private var netStartedAt = 0L
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var lastNet: Network? = null

    private fun watchNetwork() {
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val prev = lastNet
                    lastNet = network
                    // Первое срабатывание сразу после регистрации не считаем сменой сети
                    if (prev != null && prev != network && System.currentTimeMillis() - netStartedAt > 3000) {
                        netChangedAt = System.currentTimeMillis()
                    }
                }
            }
            netStartedAt = System.currentTimeMillis()
            cm.registerDefaultNetworkCallback(cb)
            netCallback = cb
        } catch (e: Throwable) {
            Log.w(TAG, "network callback", e)
        }
    }

    private fun unwatchNetwork() {
        try {
            val cb = netCallback ?: return
            (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(cb)
        } catch (e: Throwable) {
            Log.w(TAG, "network callback off", e)
        }
        netCallback = null
        lastNet = null
    }

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> requestStop()
            ACTION_NEXT -> nextRequested = true
            else -> begin()
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        requestStop()
    }

    override fun onDestroy() {
        stopFlag = true
        worker?.interrupt()
        super.onDestroy()
    }

    // ---------- запуск и остановка ----------

    private fun begin() {
        // startForeground нужно вызвать сразу после startForegroundService, иначе система убьёт сервис
        startForeground(NOTIF_ID, buildNotification())
        if (worker?.isAlive == true || Status.state == State.STOPPING) return
        stopFlag = false
        fatalError = null
        Status.applied = Apps.selected(this)
        Status.set(State.SEARCHING, "запуск")
        val t = Thread({ runLoop() }, "bypass-worker")
        worker = t
        t.start()
    }

    private fun requestStop() {
        val t = worker
        stopFlag = true
        Status.set(State.STOPPING)
        if (t != null && t.isAlive) {
            t.interrupt() // runLoop сам вызовет teardown() в finally
        } else {
            Thread({ teardown() }, "bypass-stop").start()
        }
    }

    private fun teardown() {
        unwatchNetwork()
        stopTpws()
        front?.stop()
        front = null
        if (tunnelUp) {
            try {
                TProxyService.TProxyStopService()
            } catch (e: Throwable) {
                Log.w(TAG, "TProxyStopService", e)
            }
            tunnelUp = false
        }
        try {
            tun?.close()
        } catch (e: Exception) {
            Log.w(TAG, "tun close", e)
        }
        tun = null
        val err = fatalError
        mainHandler.post {
            stopForeground(true)
            stopSelf()
            Status.set(if (err != null) State.ERROR else State.OFF, err ?: "")
        }
    }

    // ---------- основной цикл ----------

    private fun runLoop() {
        try {
            val prefs = getSharedPreferences("bypass", MODE_PRIVATE)
            front = SocksFront(Strategies.PORT, Strategies.TPWS_PORT).also { it.start() }
            watchNetwork()
            while (!stopFlag) {
                val idx = findWorkingStrategy(prefs.getInt("last3", 0))
                if (idx < 0) {
                    if (stopFlag) break
                    val why = if (lastLaunchError.isEmpty()) "" else " ($lastLaunchError)"
                    Status.set(State.SEARCHING, "ничего не подошло$why, повтор через 20 с")
                    Thread.sleep(20_000)
                    continue
                }
                prefs.edit().putInt("last3", idx).apply()
                if (!tunnelUp) startTunnel()
                val total = Strategies.ALL.size
                var base = "вариант ${idx + 1} из $total\n${Strategies.ALL[idx].title}"
                Status.set(State.ON, base + diag())

                // Пока работает, раз в WATCHDOG_MS проверяем связь. Если пользователь нажал
                // «Другой вариант», переходим к следующему вручную и автоподбор больше не вмешивается.
                var current = idx
                var manual = false
                var fails = 0
                var waited = 0L
                var ticks = 0
                netChangedAt = 0L
                while (!stopFlag) {
                    Thread.sleep(500)
                    waited += 500
                    if (nextRequested) {
                        nextRequested = false
                        manual = true
                        current = (current + 1) % total
                        val ok = try {
                            startTpws(Strategies.ALL[current])
                        } catch (e: IOException) {
                            false
                        }
                        prefs.edit().putInt("last3", current).apply()
                        val head = "вручную: вариант ${current + 1} из $total"
                        val tail = if (ok) "" else "\n(этот вариант не запустился, нажмите ещё раз)"
                        base = "$head\n${Strategies.ALL[current].title}$tail"
                        Status.set(State.ON, base + diag())
                        waited = 0
                        fails = 0
                        continue
                    }
                    ticks++
                    if (ticks % 4 == 0) Status.set(State.ON, base + diag())
                    if (manual || !Apps.autoSelect(this)) continue
                    val changed = netChangedAt
                    val netEvent = changed != 0L && System.currentTimeMillis() - changed >= NET_DEBOUNCE_MS
                    if (netEvent) {
                        // Сеть сменилась: сразу проверяем, работает ли текущий вариант
                        netChangedAt = 0L
                        waited = 0
                        Status.set(State.ON, "сеть сменилась, проверяю связь\n" + base + diag())
                        if (check()) {
                            fails = 0
                            continue
                        }
                        break
                    }
                    if (waited < WATCHDOG_MS) continue
                    waited = 0
                    if (check()) {
                        fails = 0
                    } else if (++fails >= 2) {
                        break
                    }
                }
                if (!stopFlag) Status.set(State.SEARCHING, "связь пропала, подбираю другой вариант")
            }
        } catch (e: InterruptedException) {
            Log.i(TAG, "stopped")
        } catch (e: Throwable) {
            Log.e(TAG, "fatal", e)
            fatalError = e.toString()
        } finally {
            teardown()
        }
    }

    /** Перебирает стратегии, начиная с последней рабочей. Возвращает индекс или -1. */
    private fun findWorkingStrategy(first: Int): Int {
        val n = Strategies.ALL.size
        val start = first.coerceIn(0, n - 1)
        val order = listOf(start) + (0 until n).filter { it != start }
        for ((k, idx) in order.withIndex()) {
            if (stopFlag) return -1
            Status.set(State.SEARCHING, "пробую вариант ${k + 1} из $n")
            val started = try {
                startTpws(Strategies.ALL[idx])
            } catch (e: IOException) {
                lastLaunchError = e.message ?: "не удалось запустить tpws"
                Log.w(TAG, "launch failed", e)
                false
            }
            if (started && check()) {
                Log.i(TAG, "strategy ${idx + 1}: ${Strategies.ALL[idx].title}")
                return idx
            }
            stopTpws()
        }
        return -1
    }

    // ---------- диагностика для экрана ----------

    private fun kb(v: Long): String = if (v < 1024) "$v Б" else "${v / 1024} КБ"

    /** Последние интересные строки журнала туннеля (ошибки, DNS), иначе просто последние. */
    private fun hevTail(): List<String> {
        return try {
            val f = hevLog()
            if (!f.exists()) return emptyList()
            java.io.RandomAccessFile(f, "r").use { raf ->
                val len = raf.length()
                val size = minOf(len, 12_000L).toInt()
                val buf = ByteArray(size)
                raf.seek(len - size)
                raf.readFully(buf)
                val lines = String(buf, Charsets.UTF_8).lines().filter { it.isNotBlank() }.map { it.trim().takeLast(80) }
                val keys = listOf("fail", "error", "err", "refus", "timeout", "reset", "unreach", "dns", "drop")
                val hot = lines.filter { l -> keys.any { l.lowercase().contains(it) } }
                (if (hot.isNotEmpty()) hot else lines).takeLast(5)
            }
        } catch (e: Throwable) {
            emptyList()
        }
    }

    private fun diag(): String {
        val sb = StringBuilder()
        sb.append("\nAndroid ${Build.VERSION.RELEASE}, ${Build.MODEL}")
        try {
            val st = TProxyService.TProxyGetStats()
            if (st != null && st.size >= 4) {
                sb.append("\ntx: ${st[0]} пак., ${kb(st[1])}; rx: ${st[2]} пак., ${kb(st[3])}")
            }
        } catch (e: Throwable) {
            sb.append("\nстатистика туннеля недоступна")
        }
        synchronized(tpwsTail) {
            for (l in tpwsTail.toList().takeLast(2)) sb.append("\ntpws: ").append(l)
        }
        front?.let {
            sb.append("\nфасад: принято ${it.accepted.get()}, IPv6 отклонено ${it.v6Rejected.get()}, ")
            sb.append("DNS-ошибок ${it.dnsFailed.get()}, ошибок tpws ${it.upstreamFailed.get()}")
            val dn = it.dnsFails()
            if (dn.isNotEmpty()) sb.append("\nнет DNS: ").append(dn.joinToString(", "))
            for (l in it.liveSummary()) sb.append("\nоткрыто: ").append(l)
            for (l in it.recent()) sb.append("\nитог: ").append(l)
        }
        for (l in hevTail().takeLast(1)) sb.append("\nhev: ").append(l)
        return sb.toString()
    }

    // ---------- tpws ----------

    /** Запускает tpws с подробным журналом; если такой флаг не поддержан, повторяет без него. */
    private fun startTpws(s: Strategy): Boolean {
        if (launchTpws(s, true)) return true
        val dead = tpws?.alive() != true
        return if (dead && !stopFlag) launchTpws(s, false) else false
    }

    private fun launchTpws(s: Strategy, debug: Boolean): Boolean {
        stopTpws()
        synchronized(tpwsTail) { tpwsTail.clear() }
        val bin = File(applicationInfo.nativeLibraryDir, "libtpws.so")
        if (!bin.exists()) throw IllegalStateException("в приложении нет libtpws.so (нативная сборка не выполнена)")

        val cmd = ArrayList<String>()
        cmd += bin.absolutePath
        cmd += listOf("--socks", "--port=${Strategies.TPWS_PORT}", "--bind-addr=127.0.0.1")
        if (debug) cmd += "--debug=1"
        cmd += s.args

        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        tpws = p
        Thread {
            try {
                p.inputStream.bufferedReader().forEachLine {
                    Log.d(TAG, "tpws: $it")
                    synchronized(tpwsTail) {
                        tpwsTail.addLast(it.take(80))
                        while (tpwsTail.size > 6) tpwsTail.removeFirst()
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "tpws log closed")
            }
        }.apply { isDaemon = true }.start()

        repeat(20) {
            if (!p.alive()) return false
            if (portOpen()) return true
            Thread.sleep(100)
        }
        return false
    }

    private fun stopTpws() {
        tpws?.destroy()
        tpws = null
    }

    private fun Process.alive(): Boolean =
        try {
            exitValue()
            false
        } catch (e: IllegalThreadStateException) {
            true
        }

    private fun portOpen(): Boolean =
        try {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", Strategies.TPWS_PORT), 200) }
            true
        } catch (e: Exception) {
            false
        }

    // ---------- проверка доступности YouTube через tpws ----------

    private fun check(): Boolean {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", Strategies.PORT))
        return CHECK_URLS.all { reach(it, proxy) }
    }

    private fun reach(url: String, proxy: Proxy): Boolean =
        try {
            val c = URL(url).openConnection(proxy) as HttpURLConnection
            c.connectTimeout = 5000
            c.readTimeout = 5000
            c.instanceFollowRedirects = false
            val code = c.responseCode
            c.disconnect()
            code > 0
        } catch (e: Exception) {
            false
        }

    // ---------- tun + hev-socks5-tunnel ----------

    private fun hevLog() = File(filesDir, "hev.log")

    private fun startTunnel() {
        hevLog().delete()
        val cfg = File(filesDir, "hev.yml")
        // DNS запросы приложений перехватывает mapdns внутри hev-socks5-tunnel:
        // приложению возвращается «фиктивный» IP, а в SOCKS5 уходит имя домена,
        // и разрешает его уже tpws. UDP (QUIC) не поддерживается, поэтому YouTube
        // переключается на TCP.
        cfg.writeText(
            """
            tunnel:
              mtu: 8500
              ipv4: 198.18.0.1
              ipv6: 'fc00::1'
            socks5:
              port: ${Strategies.PORT}
              address: 127.0.0.1
              udp: 'udp'
            mapdns:
              address: 198.18.0.2
              port: 53
              network: 100.64.0.0
              netmask: 255.192.0.0
              cache-size: 10000
            misc:
              task-stack-size: 24576
              log-file: ${hevLog().absolutePath}
              log-level: debug
            """.trimIndent() + "\n"
        )

        val builder = Builder()
            .setSession("Обход блокировок")
            .setMtu(8500)
            .addAddress("198.18.0.1", 32)
            .addRoute("0.0.0.0", 0)
            .addAddress("fc00::1", 128)
            .addRoute("::", 0)
            .addDnsServer("198.18.0.2")
        // Режим выбора приложений: в туннель попадают только отмеченные приложения.
        // Если ничего не выбрано, обход работает для всех приложений, кроме самого себя.
        var added = 0
        for (pkg in Status.applied) {
            try {
                builder.addAllowedApplication(pkg)
                added++
            } catch (e: PackageManager.NameNotFoundException) {
                Log.w(TAG, "нет приложения $pkg")
            }
        }
        if (added == 0) builder.addDisallowedApplication(packageName)

        val pfd = builder.establish() ?: throw IllegalStateException("не получено разрешение на VPN")
        tun = pfd
        TProxyService.TProxyStartService(cfg.absolutePath, pfd.fd)
        tunnelUp = true
    }

    // ---------- уведомление ----------

    private fun buildNotification(): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val b = if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Обход блокировок", NotificationManager.IMPORTANCE_LOW)
            )
            Notification.Builder(this, CHANNEL)
        } else {
            Notification.Builder(this)
        }
        return b.setContentTitle("Обход блокировок включён")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .build()
    }
}
