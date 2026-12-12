package com.example.dpibypass

import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Локальный SOCKS5-фасад перед tpws.
 *
 * Зачем: tpws сам превращает домен в адрес и может выбрать IPv6, которого в сети нет
 * («Network is unreachable»). Фасад превращает домен в IPv4 сам и передаёт tpws уже готовый
 * IPv4-адрес. Запросы с IPv6-адресом и UDP отклоняются сразу, чтобы приложение быстро
 * переключилось на IPv4/TCP, а не ждало таймаута.
 */
class SocksFront(private val port: Int, private val upstreamPort: Int) {

    val accepted = AtomicInteger()
    val v6Rejected = AtomicInteger()
    val dnsFailed = AtomicInteger()
    val upstreamFailed = AtomicInteger()

    /** Одно проходящее соединение: адрес, счётчики байт и время начала. */
    private class Conn(val name: String, val ip: String, val port: Int) {
        val up = AtomicLong()
        val down = AtomicLong()
        val t0 = System.currentTimeMillis()
    }

    private val interesting = Regex(
        "youtube|youtu\\.be|googlevideo|googleapis|ytimg|ggpht|gstatic|gvt1|gvt2|google",
        RegexOption.IGNORE_CASE
    )
    private val live = ConcurrentHashMap.newKeySet<Conn>()
    private val finished = java.util.concurrent.ConcurrentLinkedDeque<String>()
    private val dnsFailNames = java.util.concurrent.ConcurrentLinkedDeque<String>()

    private fun note(s: String) {
        finished.addLast(s)
        while (finished.size > 5) finished.pollFirst()
    }

    /** Соединения к Google/YouTube, которые прямо сейчас открыты: адрес, байты туда и обратно, возраст. */
    fun liveSummary(): List<String> {
        val now = System.currentTimeMillis()
        return live.sortedBy { it.t0 }.takeLast(4).map {
            "${it.name}→${it.ip}:${it.port} ↑${it.up.get()} ↓${it.down.get()} ${(now - it.t0) / 1000}с"
        }
    }

    /** Завершённые соединения к Google/YouTube. */
    fun recent(): List<String> = finished.toList().takeLast(4)

    /** Домены, для которых не нашёлся IPv4-адрес. */
    fun dnsFails(): List<String> = dnsFailNames.toList().takeLast(4)

    private val pool = Executors.newCachedThreadPool()
    private val active = ConcurrentHashMap.newKeySet<Socket>()
    private val cache = ConcurrentHashMap<String, Pair<Long, ByteArray>>()

    @Volatile private var server: ServerSocket? = null
    @Volatile private var running = false

    private val loopback: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    fun start() {
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(loopback, port))
        server = s
        running = true
        pool.execute {
            while (running) {
                val c = try {
                    s.accept()
                } catch (e: IOException) {
                    break
                }
                pool.execute { handle(c) }
            }
        }
    }

    fun stop() {
        running = false
        try {
            server?.close()
        } catch (e: IOException) {
            // уже закрыт
        }
        server = null
        for (s in active) closeQuietly(s)
        active.clear()
        pool.shutdownNow()
    }

    private fun handle(c: Socket) {
        accepted.incrementAndGet()
        active.add(c)
        var up: Socket? = null
        try {
            c.tcpNoDelay = true
            c.soTimeout = 15_000
            val cin = c.getInputStream()
            val cout = c.getOutputStream()

            // приветствие: VER, число методов, методы
            if (cin.readU() != 5) return
            cin.readN(cin.readU())
            cout.write(byteArrayOf(5, 0))
            cout.flush()

            // запрос: VER, CMD, RSV, ATYP
            if (cin.readU() != 5) return
            val cmd = cin.readU()
            cin.readU()
            val atyp = cin.readU()
            if (cmd != 1) {
                // UDP ASSOCIATE и прочее не поддерживаются
                reply(cout, 7)
                return
            }
            var name = ""
            val ip: ByteArray = when (atyp) {
                1 -> {
                    val b = cin.readN(4)
                    name = b.joinToString(".") { (it.toInt() and 0xFF).toString() }
                    b
                }
                3 -> {
                    name = String(cin.readN(cin.readU()), Charsets.ISO_8859_1)
                    val r = resolve4(name)
                    if (r == null) {
                        dnsFailed.incrementAndGet()
                        dnsFailNames.addLast(name)
                        while (dnsFailNames.size > 6) dnsFailNames.pollFirst()
                        reply(cout, 4)
                        return
                    }
                    r
                }
                else -> {
                    // IPv6 и неизвестные типы адресов: сразу отказ
                    v6Rejected.incrementAndGet()
                    reply(cout, 8)
                    return
                }
            }
            val port = (cin.readU() shl 8) or cin.readU()

            // соединение с tpws и передача ему IPv4-адреса
            val u = Socket()
            up = u
            active.add(u)
            u.tcpNoDelay = true
            u.connect(InetSocketAddress(loopback, upstreamPort), 3000)
            u.soTimeout = 15_000
            val uin = u.getInputStream()
            val uout = u.getOutputStream()
            uout.write(byteArrayOf(5, 1, 0))
            uout.flush()
            if (uin.readU() != 5 || uin.readU() != 0) {
                upstreamFailed.incrementAndGet()
                reply(cout, 1)
                return
            }
            uout.write(
                byteArrayOf(
                    5, 1, 0, 1, ip[0], ip[1], ip[2], ip[3],
                    (port shr 8).toByte(), (port and 0xFF).toByte()
                )
            )
            uout.flush()
            if (uin.readU() != 5) {
                upstreamFailed.incrementAndGet()
                reply(cout, 1)
                return
            }
            val rep = uin.readU()
            uin.readU()
            when (uin.readU()) {
                1 -> uin.readN(4)
                3 -> uin.readN(uin.readU())
                4 -> uin.readN(16)
                else -> uin.readN(0)
            }
            uin.readN(2)
            if (rep != 0) {
                upstreamFailed.incrementAndGet()
                reply(cout, rep)
                return
            }
            reply(cout, 0)

            c.soTimeout = 0
            u.soTimeout = 0
            val conn = Conn(name, ip.joinToString(".") { (it.toInt() and 0xFF).toString() }, port)
            val watch = interesting.containsMatchIn(name)
            if (watch) live.add(conn)
            pipe(c, u, conn)
            if (watch) {
                live.remove(conn)
                note("${conn.name}→${conn.ip}:${conn.port} ↑${conn.up.get()} ↓${conn.down.get()} ${(System.currentTimeMillis() - conn.t0) / 1000}с")
            }
        } catch (e: IOException) {
            // соединение оборвалось, это нормально
        } finally {
            closeQuietly(c)
            closeQuietly(up)
            active.remove(c)
            if (up != null) active.remove(up)
        }
    }

    /** Гоним данные в обе стороны; когда любая сторона закрылась, закрываем обе. */
    private fun pipe(a: Socket, b: Socket, conn: Conn) {
        pool.execute {
            if (forwardFirst(a, b, conn.up)) copy(a, b, conn.up)
            closeQuietly(a)
            closeQuietly(b)
        }
        copy(b, a, conn.down)
        closeQuietly(a)
        closeQuietly(b)
    }

    /**
     * Первый блок от приложения (обычно TLS ClientHello) собираем целиком и отдаём tpws одним куском.
     * Иначе большой ClientHello (1,5-2,5 КБ у современных приложений) может прийти двумя частями,
     * tpws не опознает его и не применит обход.
     */
    private fun forwardFirst(from: Socket, to: Socket, counter: AtomicLong): Boolean {
        try {
            val i = from.getInputStream()
            val o = to.getOutputStream()
            val buf = ByteArray(16 * 1024 + 5)
            var have = i.read(buf)
            if (have < 0) return false
            if (have >= 5 && buf[0].toInt() == 0x16) {
                val need = 5 + (((buf[3].toInt() and 0xFF) shl 8) or (buf[4].toInt() and 0xFF))
                if (need <= buf.size) {
                    from.soTimeout = 300
                    try {
                        while (have < need) {
                            val r = i.read(buf, have, need - have)
                            if (r < 0) break
                            have += r
                        }
                    } catch (e: java.net.SocketTimeoutException) {
                        // остальное не пришло, отправляем что есть
                    }
                    from.soTimeout = 0
                }
            }
            o.write(buf, 0, have)
            o.flush()
            counter.addAndGet(have.toLong())
            return true
        } catch (e: IOException) {
            return false
        }
    }

    private fun copy(from: Socket, to: Socket, counter: AtomicLong) {
        val buf = ByteArray(16 * 1024)
        try {
            val i = from.getInputStream()
            val o = to.getOutputStream()
            while (true) {
                val n = i.read(buf)
                if (n < 0) break
                o.write(buf, 0, n)
                o.flush()
                counter.addAndGet(n.toLong())
            }
        } catch (e: IOException) {
            // одна из сторон закрылась
        }
    }

    /**
     * Серверы Google отвечают на любое своё имя по любому адресу. Адрес именно youtubei.googleapis.com
     * у провайдера может не работать, поэтому для него берём адрес соседнего рабочего имени.
     */
    private val alias = mapOf("youtubei.googleapis.com" to "android.googleapis.com")

    private fun resolve4(name: String): ByteArray? {
        val now = System.currentTimeMillis()
        val hit = cache[name]
        if (hit != null && now - hit.first < 60_000) return hit.second
        // сначала публичные DNS напрямую; если они недоступны или не знают имя, системный
        val lookup = alias[name] ?: name
        val bytes = Dns.resolveA(lookup) ?: try {
            InetAddress.getAllByName(lookup).filterIsInstance<Inet4Address>().firstOrNull()?.address
        } catch (e: IOException) {
            null
        } ?: return null
        cache[name] = Pair(now, bytes)
        return bytes
    }

    private fun reply(out: java.io.OutputStream, code: Int) {
        try {
            out.write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
            out.flush()
        } catch (e: IOException) {
            // клиент уже ушёл
        }
    }

    private fun closeQuietly(s: Socket?) {
        try {
            s?.close()
        } catch (e: IOException) {
            // не страшно
        }
    }

    private fun InputStream.readU(): Int {
        val v = read()
        if (v < 0) throw IOException("eof")
        return v
    }

    private fun InputStream.readN(n: Int): ByteArray {
        val b = ByteArray(n)
        var o = 0
        while (o < n) {
            val r = read(b, o, n - o)
            if (r < 0) throw IOException("eof")
            o += r
        }
        return b
    }
}
