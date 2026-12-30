package pl.czekoloczek.lepszasiec

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TrafficStats
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock

/** Measures both links in rounds and keeps the traffic on the one that [Decider] picks. */
class SwitchService : Service() {
    private lateinit var prefs: Prefs
    private lateinit var connectivity: ConnectivityManager
    private lateinit var power: PowerManager
    private val thread = HandlerThread("engine").apply { start() }
    private val engine = Handler(thread.looper)

    private val links = Link.entries.associateWith { LinkState() }
    private val decider = Decider()
    private var root: RootChannel? = null
    private var rootReady = false
    private var androidRun = "unknown"
    private var stopped = false
    private var wifiMarkedBad = false
    private var roundNumber = 0
    private var mobileSeen = -1L
    private var problem: String? = null
    private var test: SwitchTest? = null
    private var defaultLink: Link? = null
    private var vpn = false

    private class LinkState {
        var network: Network? = null
        var caps: NetworkCapabilities? = null
        val stats = LinkStats()
        var waitingFor: String? = null
        var lastSpeedAt = -1_000_000L
        var lastError = ""
        var callback: ConnectivityManager.NetworkCallback? = null
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        connectivity = getSystemService(ConnectivityManager::class.java)
        power = getSystemService(PowerManager::class.java)
        val channel = NotificationChannel(CHANNEL, "Działanie", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        startForeground(1, notification("Uruchamiam…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        State.log("Start, wersja ${BuildConfig.VERSION_NAME}")
        connectivity.registerDefaultNetworkCallback(defaultCallback, engine)
        engine.post { hold(Link.WIFI); hold(Link.CELL); openRoot(); round() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> stopSelf()
            TEST -> engine.post { startTest() }
            SETTINGS -> engine.post { apply(); engine.removeCallbacks(nextRound); round() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        engine.post {
            stopped = true
            engine.removeCallbacksAndMessages(null)
            links.values.forEach { state -> state.callback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } } }
            runCatching { connectivity.unregisterNetworkCallback(defaultCallback) }
            root?.close()
            prefs.riskyRun = ""
            State.log("Stop, system wybiera sieć sam")
            State.view = View()
            thread.quitSafely()
        }
        super.onDestroy()
    }

    // --- networks

    /** Asking for a link keeps it connected also when the other one carries the traffic. */
    private fun hold(link: Link) {
        val state = links.getValue(link)
        if (state.callback != null) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (state.network != network) {
                    state.network = network
                    state.stats.clear()
                    state.waitingFor = null
                    state.lastSpeedAt = -1_000_000L
                    State.log("${name(link)}: połączono")
                }
                state.caps = caps
            }

            override fun onLost(network: Network) {
                if (state.network != network) return
                state.network = null
                state.caps = null
                state.stats.clear()
                State.log("${name(link)}: rozłączono")
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addTransportType(if (link == Link.WIFI) NetworkCapabilities.TRANSPORT_WIFI else NetworkCapabilities.TRANSPORT_CELLULAR)
            .build()
        connectivity.requestNetwork(request, callback, engine)
        state.callback = callback
    }

    private val defaultCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            val now = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Link.WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Link.CELL
                else -> null
            }
            if (now == defaultLink) return
            defaultLink = now
            countMobile()
            State.log("Ruch idzie teraz przez: ${now?.let(::name) ?: "inną sieć"}")
            test?.defaultChanged(now)
            publish()
        }

        override fun onLost(network: Network) { defaultLink = null; publish() }
    }

    /** Null when the link may be used, otherwise why not. */
    private fun blocked(link: Link): String? {
        val state = links.getValue(link)
        val caps = state.caps ?: return if (link == Link.WIFI) "brak połączenia" else "brak połączenia lub dane wyłączone"
        return when {
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) -> "wymaga zalogowania na stronie"
            link == Link.WIFI -> null
            !prefs.roaming && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) -> "roaming, nie używam"
            prefs.limitReached -> "dzienny limit wykorzystany"
            else -> null
        }
    }

    // --- root

    private fun openRoot() {
        rootReady = false
        root = try {
            RootChannel(this, { line -> engine.post { fromRoot(line) } }, { error -> engine.post { rootEnded(error) } })
        } catch (e: Exception) {
            rootEnded(e.message ?: "")
            null
        }
    }

    private fun rootEnded(error: String) {
        if (stopped) return
        root = null
        rootReady = false
        wifiMarkedBad = false
        links.values.forEach { it.waitingFor = null }
        if (problem == null) State.log("Brak dostępu do roota. $error")
        problem = "Brak dostępu do roota. Włącz go dla „Lepsza sieć” w menedżerze roota (BakaSU), ponowię sam."
        publish()
        engine.postDelayed({ if (!stopped && root == null) openRoot() }, 10_000)
    }

    private fun fromRoot(line: String) {
        val words = line.split(' ', limit = 6)
        when (words[0]) {
            "ready" -> {
                androidRun = words.getOrElse(2) { "unknown" }
                val before = prefs.riskyRun
                prefs.riskyRun = ""
                if (before.isNotEmpty() && before != androidRun) {
                    State.log("Zatrzymane: Android zrestartował się zaraz po poprzednim przełączeniu. Włącz ponownie, żeby spróbować jeszcze raz.")
                    stopSelf()
                    return
                }
                rootReady = true
                problem = null
                State.log("Pomocnik działa (uid ${words.getOrNull(1)})")
                apply()
                engine.removeCallbacks(nextRound)
                round()
            }
            "probe" -> {
                val link = Link.entries.firstOrNull { links.getValue(it).waitingFor == words[1] } ?: return
                val state = links.getValue(link)
                state.waitingFor = null
                val used = words[4].toLongOrNull() ?: 0
                if (link == Link.CELL && defaultLink != Link.CELL) prefs.addUsed(used)
                val error = words.getOrElse(5) { "" }.trim()
                record(link, Sample(words[2].toInt().takeIf { it >= 0 }, words[3].toInt().takeIf { it >= 0 }), error)
                if (links.values.all { it.waitingFor == null }) evaluate()
            }
            "refused" -> State.log("Pomocnik nie mógł porzucić roota i odmówił pracy ($line)")
            "wifi" -> State.log("Usługa Wi-Fi: ${line.removePrefix("wifi ")}")
        }
    }

    /** Moves the traffic to where the mode or the decider wants it. */
    private fun apply() {
        val now = SystemClock.elapsedRealtime()
        when (prefs.mode) {
            Mode.WIFI -> decider.force(Link.WIFI, now)
            Mode.CELL -> decider.force(if (blocked(Link.CELL) == null) Link.CELL else Link.WIFI, now)
            Mode.AUTO -> Unit
        }
        val bad = (test?.wantBad ?: (decider.current == Link.CELL)) && links.getValue(Link.WIFI).network != null
        if (bad != wifiMarkedBad && rootReady) {
            wifiMarkedBad = bad
            prefs.riskyRun = androidRun
            engine.removeCallbacks(survived)
            engine.postDelayed(survived, 10_000)
            root?.send(if (bad) "wifi bad" else "wifi auto")
        }
        publish()
    }

    private val survived = Runnable { prefs.riskyRun = "" }

    // --- rounds

    private val nextRound = Runnable { round() }

    private fun round() {
        if (stopped) return
        countMobile()
        val active = power.isInteractive || test != null
        if (rootReady) {
            val now = SystemClock.elapsedRealtime()
            val id = ++roundNumber
            for ((link, state) in links) {
                val network = state.network
                if (network == null || blocked(link) != null) { state.waitingFor = null; continue }
                state.waitingFor = "$id-${link.name}"
                // The speed of an idle mobile link is checked less often, because it is paid for.
                val every = if (link == Link.CELL && defaultLink != Link.CELL) 120_000 else 60_000
                val speed = prefs.speed && active && now - state.lastSpeedAt >= every
                if (speed) state.lastSpeedAt = now
                root?.send("probe ${state.waitingFor} ${network.networkHandle} ${if (speed) SPEED_BYTES else 0}")
            }
            engine.postDelayed({ timeout(id) }, 9_000)
            if (links.values.all { it.waitingFor == null }) evaluate()
        }
        engine.removeCallbacks(nextRound)
        val trouble = links.values.any { it.network != null && it.stats.failuresInRow == 1 }
        engine.postDelayed(nextRound, if (!active) 60_000L else if (trouble) 4_000 else 10_000)
    }

    private fun timeout(id: Int) {
        val late = links.filterValues { it.waitingFor?.startsWith("$id-") == true }
        if (late.isEmpty()) return
        late.forEach { (link, state) -> state.waitingFor = null; record(link, Sample(null), "brak odpowiedzi w 9 s") }
        evaluate()
    }

    private fun record(link: Link, sample: Sample, error: String) {
        val state = links.getValue(link)
        state.stats.add(sample, SystemClock.elapsedRealtime())
        if (error.isNotEmpty() && error != state.lastError) State.log("${name(link)}: $error")
        state.lastError = error
        test?.sample(link, sample, error)
    }

    private var summaryAt = -1_000_000L

    private fun evaluate() {
        val time = SystemClock.elapsedRealtime()
        if (time - summaryAt >= 5 * 60_000 && links.values.any { it.stats.measured }) {
            summaryAt = time
            State.log("Pomiar: Wi-Fi ${sum(Link.WIFI)}; dane ${sum(Link.CELL)}")
        }
        if (test == null && prefs.mode == Mode.AUTO) {
            val now = SystemClock.elapsedRealtime()
            val wifi = links.getValue(Link.WIFI).stats
            val cell = links.getValue(Link.CELL).stats
            val bothSpeeds = wifi.kbps(now) != null && cell.kbps(now) != null
            val verdict = decider.round(
                now, wifi.pageMs(now, bothSpeeds), cell.pageMs(now, bothSpeeds),
                blocked(Link.WIFI) == null, blocked(Link.CELL) == null,
            )
            if (verdict != null) {
                State.log("Wybieram ${name(verdict.link)}: ${verdict.reason} (Wi-Fi ${sum(Link.WIFI)}, dane ${sum(Link.CELL)})")
            }
        }
        apply()
    }

    private fun sum(link: Link): String {
        val stats = links.getValue(link).stats
        val speed = stats.kbps(SystemClock.elapsedRealtime())
        return "${stats.rttMs ?: "–"} ms, ${stats.lossPercent ?: "–"}% błędów${if (speed != null) ", ${speed / 1000.0} Mb/s" else ""}"
    }

    /** Everything that goes through mobile data while this app keeps the traffic there counts towards the limit. */
    private fun countMobile() {
        val total = TrafficStats.getMobileRxBytes() + TrafficStats.getMobileTxBytes()
        if (mobileSeen in 0..total && wifiMarkedBad) prefs.addUsed(total - mobileSeen)
        mobileSeen = total
    }

    // --- the test started from the screen

    private fun startTest() {
        if (test != null) return
        test = SwitchTest().also { it.start() }
        publish()
    }

    /** Moves the traffic to mobile data and back, and writes down whether the phone really did it. */
    private inner class SwitchTest {
        var wantBad: Boolean? = null
            private set
        private val seen = HashSet<Link>()
        private var step = 0
        private var stepAt = 0L

        fun start() {
            State.log("TEST: początek, tryb ${prefs.mode}, VPN ${if (vpn) "włączony" else "wyłączony"}")
            if (!rootReady) return finish("nie ma dostępu do roota")
            for (link in Link.entries) blocked(link)?.let { return finish("${name(link)}: $it") }
            wantBad = false
            apply()
            engine.removeCallbacks(nextRound)
            round()
            engine.postDelayed({ if (step == 0 && test === this) finish("pomiar nie skończył się w 25 s") }, 25_000)
        }

        fun sample(link: Link, sample: Sample, error: String) {
            if (step != 0) return
            if (sample.rttMs != null) State.log("TEST: ${name(link)} odpowiada w ${sample.rttMs} ms${sample.kbps?.let { ", ${it / 1000.0} Mb/s" } ?: ""}")
            else State.log("TEST: ${name(link)} nie odpowiada. $error")
            seen += link
            if (seen.size == 2) {
                if (defaultLink == Link.CELL) State.log("TEST: ruch już szedł przez dane komórkowe")
                next(1, true)
            }
        }

        fun defaultChanged(link: Link?) {
            val took = SystemClock.elapsedRealtime() - stepAt
            if (step == 1 && link == Link.CELL) { State.log("TEST: przejście na dane komórkowe: OK, $took ms"); engine.postDelayed({ next(2, false) }, 4_000) }
            if (step == 2 && link == Link.WIFI) { State.log("TEST: powrót na Wi-Fi: OK, $took ms"); finish(null) }
        }

        private fun next(number: Int, bad: Boolean) {
            if (test !== this) return
            step = number
            stepAt = SystemClock.elapsedRealtime()
            wantBad = bad
            apply()
            engine.postDelayed({ if (step == number && test === this) finish(if (bad) "telefon nie przeszedł na dane komórkowe w 20 s" else "telefon nie wrócił na Wi-Fi w 20 s") }, 20_000)
        }

        private fun finish(error: String?) {
            State.log(if (error == null) "TEST: wszystko działa" else "TEST: nieudany, $error")
            test = null
            decider.force(Link.WIFI, SystemClock.elapsedRealtime())
            apply()
        }
    }

    // --- screen and notification

    private var shown = ""

    private fun publish() {
        if (stopped) return
        val now = SystemClock.elapsedRealtime()
        fun view(link: Link): LinkView {
            val state = links.getValue(link)
            val note = blocked(link) ?: if (state.stats.dead) "nie odpowiada" else if (!state.stats.measured) "mierzę…" else ""
            return LinkView(state.network != null, note, state.stats.rttMs, state.stats.lossPercent, state.stats.kbps(now), state.stats.pageMs(now, true))
        }
        val using = defaultLink
        val status = when {
            test != null -> "Trwa test przełączania"
            using == null -> "Brak internetu"
            else -> "Używasz: ${name(using)}"
        }
        State.view = View(true, using, status, problem, view(Link.WIFI), view(Link.CELL), vpn, test != null)
        val silent = links.values.all { it.network != null && it.stats.dead }
        val problem = problem ?: if (silent) "Żadna sieć nie odpowiada na pomiar, więc wybiera Android. Szczegóły są w dzienniku." else null
        State.view = State.view.copy(problem = problem)
        val text = problem ?: when (prefs.mode) {
            Mode.AUTO -> "Wybieram lepszą sieć"
            Mode.WIFI -> "Tylko Wi-Fi"
            Mode.CELL -> "Tylko dane komórkowe"
        }
        if ("$status|$text" != shown) {
            shown = "$status|$text"
            getSystemService(NotificationManager::class.java).notify(1, notification(status, text))
        }
    }

    private fun notification(title: String, text: String = ""): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, intent(this, STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Wyłącz", stop).build())
            .build()
    }

    companion object {
        const val STOP = "stop"
        const val TEST = "test"
        const val SETTINGS = "settings"
        private const val CHANNEL = "praca"
        private const val SPEED_BYTES = 100_000

        fun intent(context: Context, action: String? = null): Intent = Intent(context, SwitchService::class.java).setAction(action)
        fun name(link: Link) = if (link == Link.WIFI) "Wi-Fi" else "dane komórkowe"
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && Prefs(context).boot) context.startForegroundService(SwitchService.intent(context))
    }
}
