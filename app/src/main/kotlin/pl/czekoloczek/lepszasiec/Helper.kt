package pl.czekoloczek.lepszasiec

import android.net.Network
import android.net.wifi.IScoreUpdateObserver
import android.net.wifi.IWifiConnectedNetworkScorer
import android.net.wifi.IWifiManager
import android.net.wifi.WifiConnectedSessionInfo
import android.os.Binder
import android.os.Process
import android.os.ServiceManager
import android.system.Os
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.system.exitProcess

/**
 * The part with more rights than an app, started from the APK with su and app_process. It talks over its standard input
 * and output, one line per message. The rights are needed twice: to tell the Wi-Fi service that the network is unusable,
 * and to measure a network past an active VPN.
 *
 * It gives root up at once and works as the adb shell user, which has all the permissions for this. It must never call
 * the Wi-Fi service as root: WifiServiceImpl.bindScorerService() looks up the packages of the caller, root has none, and
 * the null pointer restarts the whole Android (seen on Android 16, the same code is in Android 17 QPR2).
 *
 *   (at the start)                       ->  ready <uid> <which run of Android this is>
 *   probe <id> <network handle> <bytes>  ->  probe <id> <rtt ms or -1> <kbps or -1> <bytes used> <error>
 *   wifi bad | wifi auto                 ->  wifi <text>
 *
 * When the app dies, the input ends, the Wi-Fi service gets its own judgement back and this process exits. If this
 * process is killed, the Wi-Fi service notices the dead binder and does the same.
 */
object Helper {
    private val out = System.out
    private val pool = Executors.newCachedThreadPool()
    private val connections = ConcurrentHashMap<Long, Connection>()

    @JvmStatic fun main(args: Array<String>) {
        if (Process.myUid() == 0) becomeShell()
        if (Process.myUid() != SHELL_UID) {
            say("refused uid ${Process.myUid()}")
            exitProcess(1)
        }
        say("ready ${Process.myUid()} ${androidRun()}")
        try {
            while (true) {
                val words = (readlnOrNull() ?: break).trim().split(' ')
                when (words[0]) {
                    "probe" -> pool.execute { probe(words[1], words[2].toLong(), words[3].toInt()) }
                    "wifi" -> try {
                        if (words[1] == "bad") Scorer.wifiIsBad() else Scorer.release()
                    } catch (e: Throwable) {
                        say("wifi error ${describe(e)}")
                    }
                    "quit" -> break
                }
            }
        } finally {
            runCatching { Scorer.release() }
            Thread.sleep(300) // the calls to the Wi-Fi service are one-way
            exitProcess(0)
        }
    }

    /** Starts this program again as the shell user. A new program, because setuid changes only the calling thread. */
    private fun becomeShell() {
        if (System.getenv(RESTARTED) != null) return
        // Name lookups and binding to a network go through sockets that only the group inet may open. The adb shell has
        // that group, a process started by the su of KernelSU does not.
        runCatching { Os::class.java.getMethod("setgroups", IntArray::class.java).invoke(null, intArrayOf(INET_GID)) }
        Os.setgid(INET_GID)
        Os.setuid(SHELL_UID)
        val environment = System.getenv() + (RESTARTED to "1")
        Os.execve(
            "/system/bin/app_process",
            arrayOf("app_process", "/system/bin", "--nice-name=lepszasiec", Helper::class.java.name),
            environment.map { "${it.key}=${it.value}" }.toTypedArray(),
        )
    }

    /** Changes when the phone boots and also when only Android itself restarts. */
    private fun androidRun(): String = runCatching {
        val count = ProcessBuilder("getprop", "sys.system_server.start_count").start().inputStream.bufferedReader().readText().trim()
        File("/proc/sys/kernel/random/boot_id").readText().trim() + "/" + count
    }.getOrDefault("unknown")

    @Synchronized fun say(line: String) { out.println(line); out.flush() }

    fun describe(e: Throwable) = "${e.javaClass.simpleName}: ${e.message}".replace('\n', ' ').take(160)

    private fun probe(id: String, handle: Long, bytes: Int) {
        var used = 0
        try {
            var link = connections.remove(handle)
            val rtt = try {
                (link ?: Connection(handle).also { link = it }).rtt()
            } catch (e: Exception) {
                if (link?.fresh != false) throw e
                // The server closed the idle connection. That is not a failure of the network.
                link?.close()
                Connection(handle).also { link = it }.rtt()
            }
            val open = link!!
            val kbps = if (bytes > 0) open.kbps(bytes) else -1
            used = open.takeUsed()
            open.fresh = false
            connections.put(handle, open)?.close()
            say("probe $id $rtt $kbps $used ")
        } catch (e: Throwable) {
            say("probe $id -1 -1 $used ${describe(e)}")
        }
    }

    /** A kept-alive HTTPS connection over one network. */
    private class Connection(handle: Long) {
        private val socket: Socket
        private val input: InputStream
        private var used = 0
        var fresh = true

        init {
            val network = Network.fromNetworkHandle(handle)
            val address = network.getAllByName(HOST).firstOrNull() ?: error("brak adresu")
            val plain = Socket()
            network.bindSocket(plain)
            try {
                plain.connect(InetSocketAddress(address, 443), TIMEOUT_MS)
                plain.soTimeout = TIMEOUT_MS
                plain.tcpNoDelay = true
                val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(plain, HOST, 443, true) as SSLSocket
                tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                tls.startHandshake()
                socket = tls
                input = tls.inputStream.buffered(32 * 1024)
            } catch (e: Throwable) {
                plain.close()
                throw e
            }
            used += 5000
        }

        /** The better of two empty requests: the first one also wakes the radio up. */
        fun rtt(): Int = minOf(get(0).first, get(0).first)

        /** Kilobits per second, or -1 when the server refuses to send. */
        fun kbps(bytes: Int): Int {
            val (_, downloadMs, received) = get(bytes)
            if (received < bytes) return -1
            return (received * 8L / downloadMs.coerceAtLeast(1)).coerceAtMost(100_000).toInt()
        }

        /** Time to the first byte, time from the first byte to the last one, size of the body. */
        private fun get(bytes: Int): Triple<Int, Int, Int> {
            val request = "GET /__down?bytes=$bytes HTTP/1.1\r\nHost: $HOST\r\nUser-Agent: LepszaSiec\r\n" +
                "Accept-Encoding: identity\r\nConnection: keep-alive\r\n\r\n"
            val start = System.nanoTime()
            socket.outputStream.apply { write(request.toByteArray()); flush() }
            val status = line()
            val first = System.nanoTime()
            if (!status.startsWith("HTTP/1.1 ")) error("odpowiedź: ${status.take(40)}")
            var length = 0
            var chunked = false
            while (true) {
                val header = line().lowercase()
                if (header.isEmpty()) break
                if (header.startsWith("content-length:")) length = header.substringAfter(':').trim().toInt()
                if (header.startsWith("transfer-encoding:") && "chunked" in header) chunked = true
            }
            var body = 0
            if (chunked) {
                while (true) {
                    val size = line().substringBefore(';').trim().toInt(16)
                    skip(size)
                    line()
                    if (size == 0) break
                    body += size
                }
            } else {
                skip(length)
                body = length
            }
            val end = System.nanoTime()
            used += request.length + 600 + body
            val ok = status.startsWith("HTTP/1.1 200")
            return Triple(ms(first - start), ms(end - first), if (ok) body else 0)
        }

        private fun ms(nanos: Long) = (nanos / 1_000_000).toInt()

        private fun line(): String {
            val text = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) error("połączenie zamknięte")
                if (c == '\n'.code) return text.toString().trimEnd('\r')
                text.append(c.toChar())
                if (text.length > 16_384) error("za długi nagłówek")
            }
        }

        private fun skip(count: Int) {
            val buffer = ByteArray(16 * 1024)
            var left = count
            while (left > 0) {
                val read = input.read(buffer, 0, minOf(left, buffer.size))
                if (read < 0) error("połączenie zamknięte")
                left -= read
            }
        }

        fun takeUsed() = used.also { used = 0 }

        fun close() { runCatching { socket.close() } }
    }

    /** Registered with the Wi-Fi service only while Wi-Fi is to be avoided, so its own judgement works at other times. */
    private object Scorer : IWifiConnectedNetworkScorer.Stub() {
        private val death = Binder()
        private var observer: IScoreUpdateObserver? = null
        private var session = -1
        private var registered = false

        private fun service(): IWifiManager =
            IWifiManager.Stub.asInterface(ServiceManager.getService("wifi") ?: error("brak usługi Wi-Fi"))

        @Synchronized fun wifiIsBad() {
            if (!registered) {
                val wifi = service()
                if (!wifi.setWifiConnectedNetworkScorer(death, this)) {
                    // Another one is registered, usually Google's. Only one is allowed at a time.
                    wifi.clearWifiConnectedNetworkScorer()
                    Thread.sleep(200)
                    check(wifi.setWifiConnectedNetworkScorer(death, this)) { "usługa Wi-Fi odmówiła" }
                    say("wifi replaced")
                }
                registered = true
            }
            tell()
        }

        @Synchronized fun release() {
            if (!registered) return
            if (session >= 0) observer?.notifyStatusUpdate(session, true)
            Thread.sleep(200)
            service().clearWifiConnectedNetworkScorer()
            registered = false
            session = -1
            say("wifi auto")
        }

        private fun tell() {
            val target = observer
            if (session < 0 || target == null) return
            target.notifyStatusUpdate(session, false)
            say("wifi bad session $session")
        }

        @Synchronized override fun onStart(sessionInfo: WifiConnectedSessionInfo) {
            session = sessionInfo.sessionId
            tell()
        }

        @Synchronized override fun onStop(sessionId: Int) { if (sessionId == session) session = -1 }

        @Synchronized override fun onSetScoreUpdateObserver(observer: IScoreUpdateObserver) {
            this.observer = observer
            tell()
        }

        override fun onNetworkSwitchAccepted(sessionId: Int, targetNetworkId: Int, targetBssid: String?) = Unit
        override fun onNetworkSwitchRejected(sessionId: Int, targetNetworkId: Int, targetBssid: String?) = Unit
        override fun onL3DataStallSuspected(sessionId: Int) = Unit
    }

    private const val HOST = "speed.cloudflare.com"
    private const val TIMEOUT_MS = 4000
    private const val SHELL_UID = 2000
    private const val INET_GID = 3003
    private const val RESTARTED = "LEPSZASIEC_SHELL"
}
