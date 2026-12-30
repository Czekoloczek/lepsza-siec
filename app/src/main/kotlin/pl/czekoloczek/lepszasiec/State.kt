package pl.czekoloczek.lepszasiec

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter

enum class Mode { AUTO, WIFI, CELL }

/** What the screen shows about one link. */
data class LinkView(
    val present: Boolean = false,
    val note: String = "",
    val rttMs: Int? = null,
    val lossPercent: Int? = null,
    val kbps: Int? = null,
    val pageMs: Double? = null,
)

data class View(
    val running: Boolean = false,
    val using: Link? = null,
    val status: String = "Wyłączone",
    val problem: String? = null,
    val wifi: LinkView = LinkView(),
    val cell: LinkView = LinkView(),
    val vpn: Boolean = false,
    val testing: Boolean = false,
)

/** The state shared by the service and the screen. Listeners are called on the main thread. */
object State {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<() -> Unit>()
    private val journal = ArrayDeque<String>()

    @Volatile var view = View()
        set(value) { field = value; changed() }

    fun listen(listener: () -> Unit) { listeners += listener; listener() }
    fun forget(listener: () -> Unit) { listeners -= listener }
    fun changed() { main.post { listeners.toList().forEach { it() } } }

    /** No network names and no addresses in here: the user sends this text to others. */
    @Synchronized fun log(text: String) {
        journal.addLast("${LocalTime.now().format(TIME)}  $text")
        if (journal.size > 500) journal.removeFirst()
        changed()
    }

    @Synchronized fun journal(last: Int = Int.MAX_VALUE): List<String> = journal.takeLast(last)

    private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss")
}

class Prefs(context: Context) {
    private val store = context.getSharedPreferences("ustawienia", Context.MODE_PRIVATE)

    var mode: Mode
        get() = Mode.valueOf(store.getString("mode", null) ?: Mode.AUTO.name)
        set(value) = store.edit().putString("mode", value.name).apply()
    var roaming: Boolean
        get() = store.getBoolean("roaming", false)
        set(value) = store.edit().putBoolean("roaming", value).apply()
    var speed: Boolean
        get() = store.getBoolean("speed", true)
        set(value) = store.edit().putBoolean("speed", value).apply()
    var boot: Boolean
        get() = store.getBoolean("boot", false)
        set(value) = store.edit().putBoolean("boot", value).apply()

    /** Megabytes of mobile data a day that this app may cause; 0 is no limit. */
    var limitMb: Int
        get() = store.getInt("limit", 1000)
        set(value) = store.edit().putInt("limit", value).apply()

    /**
     * The run of Android in which the Wi-Fi service was told something, empty once Android has survived it for a while.
     * Another run at the next start means that the attempt took Android down, and the app must not repeat it by itself.
     */
    var riskyRun: String
        get() = store.getString("riskyRun", null) ?: ""
        set(value) { store.edit().putString("riskyRun", value).commit() }

    val usedBytes get() = if (store.getString("day", "") == today()) store.getLong("used", 0) else 0

    fun addUsed(bytes: Long) {
        if (bytes > 0) store.edit().putLong("used", usedBytes + bytes).putString("day", today()).apply()
    }

    val limitReached get() = limitMb > 0 && usedBytes >= limitMb * 1_000_000L

    private fun today() = LocalDate.now().toString()
}
