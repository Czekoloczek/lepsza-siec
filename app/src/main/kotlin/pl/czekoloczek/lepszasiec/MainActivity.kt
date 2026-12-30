package pl.czekoloczek.lepszasiec

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var status: TextView
    private lateinit var problem: TextView
    private lateinit var power: Button
    private lateinit var wifi: Card
    private lateinit var cell: Card
    private lateinit var modes: Map<Mode, Button>
    private lateinit var test: Button
    private lateinit var limit: Button
    private lateinit var used: TextView
    private lateinit var journal: TextView
    private val refresh: () -> Unit = { render() }

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        prefs = Prefs(this)
        val page = column().apply { setPadding(dp(16), dp(16), dp(16), dp(32)) }
        page.add(text("Lepsza sieć", 28f, TEXT, bold = true))
        status = page.add(text("", 18f, SUBTEXT), top = 4)
        problem = page.add(text("", 15f, RED), top = 8)
        power = page.add(button("") { toggle() }, top = 12)

        wifi = Card("Wi-Fi", page)
        cell = Card("Dane komórkowe", page)

        page.add(text("Co wybierać", 15f, SUBTEXT), top = 20)
        val row = LinearLayout(this)
        modes = mapOf(Mode.AUTO to "Auto", Mode.WIFI to "Tylko Wi-Fi", Mode.CELL to "Tylko dane").mapValues { (mode, label) ->
            button(label) { prefs.mode = mode; State.log("Tryb: $label"); settingsChanged() }.also {
                row.addView(it, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
            }
        }
        page.add(row, top = 6)

        page.add(text("Dane komórkowe", 15f, SUBTEXT), top = 20)
        limit = page.add(button("") { chooseLimit() }, top = 6)
        used = page.add(text("", 13f, SUBTEXT), top = 4)
        page.add(switch("Używaj danych także w roamingu", prefs.roaming) { prefs.roaming = it; settingsChanged() }, top = 6)
        page.add(switch("Mierz też prędkość (do ok. 6 MB na godzinę)", prefs.speed) { prefs.speed = it; settingsChanged() }, top = 2)
        page.add(switch("Włączaj po starcie telefonu", prefs.boot) { prefs.boot = it }, top = 2)

        test = page.add(button("Sprawdź przełączanie") { command(SwitchService.TEST) }, top = 20)
        page.add(button("Wyślij dziennik") { share() }, top = 6)
        journal = page.add(text("", 12f, SUBTEXT).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true) }, top = 12)

        val scroll = ScrollView(this).apply { setBackgroundColor(CRUST); addView(page) }
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(scroll)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    override fun onStart() { super.onStart(); State.listen(refresh) }
    override fun onStop() { State.forget(refresh); super.onStop() }

    private fun render() {
        val view = State.view
        status.text = view.status + if (view.vpn) " (z VPN)" else ""
        status.setTextColor(if (view.running) GREEN else SUBTEXT)
        problem.text = view.problem.orEmpty()
        problem.visibility = if (view.problem == null) TextView.GONE else TextView.VISIBLE
        power.text = if (view.running) "Wyłącz" else "Włącz"
        paint(power, !view.running)
        wifi.show(view.wifi, view.running && view.using == Link.WIFI)
        cell.show(view.cell, view.running && view.using == Link.CELL)
        modes.forEach { (mode, button) -> paint(button, mode == prefs.mode) }
        limit.text = if (prefs.limitMb == 0) "Limit na dobę: bez limitu" else "Limit na dobę: ${prefs.limitMb} MB"
        used.text = String.format(PL, "Dziś przez aplikację: %.1f MB", prefs.usedBytes / 1e6)
        test.isEnabled = view.running && !view.testing
        test.alpha = if (test.isEnabled) 1f else 0.5f
        journal.text = State.journal(40).reversed().joinToString("\n")
    }

    private fun toggle() {
        if (State.view.running) stopService(SwitchService.intent(this)) else startForegroundService(SwitchService.intent(this))
    }

    private fun command(action: String) { if (State.view.running) startService(SwitchService.intent(this, action)) }

    private fun settingsChanged() { command(SwitchService.SETTINGS); render() }

    private fun chooseLimit() {
        val values = intArrayOf(200, 500, 1000, 2000, 5000, 0)
        AlertDialog.Builder(this)
            .setTitle("Limit danych na dobę")
            .setItems(values.map { if (it == 0) "Bez limitu" else "$it MB" }.toTypedArray()) { _, which ->
                prefs.limitMb = values[which]
                settingsChanged()
            }
            .show()
    }

    private fun share() {
        val view = State.view
        fun line(name: String, link: LinkView) = "$name: ${link.note.ifEmpty { "działa" }}, ${link.rttMs ?: "–"} ms, " +
            "błędy ${link.lossPercent ?: "–"}%, ${link.kbps?.let { it / 1000.0 } ?: "–"} Mb/s\n"
        val text = "Lepsza sieć ${BuildConfig.VERSION_NAME}, Android ${Build.VERSION.RELEASE} (${Build.VERSION.SDK_INT})\n" +
            "Teraz: ${view.status}${if (view.vpn) ", VPN" else ""}, tryb ${prefs.mode}\n" +
            line("Wi-Fi", view.wifi) + line("Dane", view.cell) +
            State.journal().joinToString("\n")
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
    }

    // --- small view helpers

    private inner class Card(title: String, page: LinearLayout) {
        private val box = column().apply { setPadding(dp(16), dp(12), dp(16), dp(14)) }
        private val head = text(title, 18f, TEXT, bold = true)
        private val main = text("", 16f, TEXT)
        private val more = text("", 13f, SUBTEXT)

        init {
            box.addView(head); box.addView(main); box.addView(more)
            page.add(box, top = 12)
        }

        fun show(link: LinkView, used: Boolean) {
            box.background = round(BASE, if (used) GREEN else BASE)
            val page = link.pageMs
            main.text = when {
                link.note.isNotEmpty() -> link.note
                page != null -> String.format(PL, "Strona w ok. %.1f s", page / 1000)
                else -> "–"
            }
            main.setTextColor(if (page == null || link.note.isNotEmpty()) SUBTEXT else if (page < 1500) GREEN else if (page < 4000) YELLOW else RED)
            more.text = listOfNotNull(
                link.rttMs?.let { "opóźnienie $it ms" },
                link.lossPercent?.let { "błędy $it%" },
                link.kbps?.let { String.format(PL, "%.1f Mb/s", it / 1000.0) },
            ).joinToString("  ·  ")
        }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun <T : android.view.View> LinearLayout.add(view: T, top: Int = 0): T {
        addView(view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) })
        return view
    }

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        stateListAnimator = null
        setPadding(dp(8), 0, dp(8), 0)
        paint(this, false)
        setOnClickListener { action() }
    }

    private fun switch(label: String, on: Boolean, action: (Boolean) -> Unit) = Switch(this).apply {
        text = label
        textSize = 15f
        setTextColor(TEXT)
        gravity = Gravity.CENTER_VERTICAL
        minHeight = dp(48)
        isChecked = on
        thumbTintList = ColorStateList.valueOf(MAUVE)
        setOnCheckedChangeListener { _, checked -> action(checked) }
    }

    private fun paint(button: Button, strong: Boolean) {
        button.background = round(if (strong) MAUVE else SURFACE, Color.TRANSPARENT)
        button.setTextColor(if (strong) CRUST else TEXT)
    }

    private fun round(fill: Int, border: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(14).toFloat()
        setStroke(dp(2), border)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private companion object {
        val PL: Locale = Locale.forLanguageTag("pl")
        val CRUST = Color.parseColor("#11111B")
        val BASE = Color.parseColor("#1E1E2E")
        val SURFACE = Color.parseColor("#313244")
        val TEXT = Color.parseColor("#CDD6F4")
        val SUBTEXT = Color.parseColor("#A6ADC8")
        val MAUVE = Color.parseColor("#CBA6F7")
        val GREEN = Color.parseColor("#A6E3A1")
        val YELLOW = Color.parseColor("#F9E2AF")
        val RED = Color.parseColor("#F38BA8")
    }
}
