package pl.czekoloczek.lepszasiec

import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Runs the whole app on a device with Wi-Fi and mobile data. The helper gets the shell's rights instead of root's. */
@RunWith(AndroidJUnit4::class)
class SwitchingTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Before fun start() {
        RootChannel.launcher = { command ->
            val pipes = instrumentation.uiAutomation.executeShellCommandRwe(command)
            RootChannel.Streams(
                ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]),
                ParcelFileDescriptor.AutoCloseInputStream(pipes[0]),
                ParcelFileDescriptor.AutoCloseInputStream(pipes[2]),
            )
        }
        Prefs(context).apply { mode = Mode.AUTO; limitMb = 0; roaming = true }
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        SystemClock.sleep(2000)
        context.startForegroundService(SwitchService.intent(context))
        waitFor(40, "both links measured") { State.view.run { wifi.pageMs != null && cell.pageMs != null } }
    }

    @After fun stop() {
        context.stopService(SwitchService.intent(context))
        println(State.journal().joinToString("\n"))
        State.journal().forEach { android.util.Log.i("LepszaSiec", it) }
    }

    @Test fun switchesThereAndBack() {
        context.startService(SwitchService.intent(context, SwitchService.TEST))
        waitFor(80, "the test ends") { State.journal().any { "TEST: wszystko" in it || "TEST: nieudany" in it } }
        assertTrue(State.journal().joinToString("\n"), State.journal().any { "TEST: wszystko działa" in it })
    }

    @Test fun testStartedOnMobileData() {
        Prefs(context).mode = Mode.CELL
        context.startService(SwitchService.intent(context, SwitchService.SETTINGS))
        waitFor(20, "mobile data is used") { State.view.using == Link.CELL }
        val before = State.journal().size
        context.startService(SwitchService.intent(context, SwitchService.TEST))
        waitFor(80, "the test ends") { State.journal().drop(before).any { "TEST: wszystko" in it || "TEST: nieudany" in it } }
        assertTrue(State.journal().joinToString("\n"), State.journal().drop(before).any { "TEST: wszystko działa" in it })
        assertTrue("it ends where it started", State.view.using == Link.CELL)
    }

    @Test fun manualModes() {
        Prefs(context).mode = Mode.CELL
        context.startService(SwitchService.intent(context, SwitchService.SETTINGS))
        waitFor(20, "mobile data is used") { State.view.using == Link.CELL }
        Prefs(context).mode = Mode.WIFI
        context.startService(SwitchService.intent(context, SwitchService.SETTINGS))
        waitFor(20, "Wi-Fi is used") { State.view.using == Link.WIFI }
    }

    @Test fun stoppingGivesWifiBack() {
        Prefs(context).mode = Mode.CELL
        context.startService(SwitchService.intent(context, SwitchService.SETTINGS))
        waitFor(20, "mobile data is used") { State.view.using == Link.CELL }
        context.stopService(SwitchService.intent(context))
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
        waitFor(20, "Wi-Fi is the default network") {
            connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    @Test fun doesNotRepeatWhatRestartedAndroid() {
        context.stopService(SwitchService.intent(context))
        waitFor(10, "it is off") { !State.view.running }
        Prefs(context).riskyRun = "an earlier run of Android"
        context.startForegroundService(SwitchService.intent(context))
        waitFor(20, "it stops by itself") { State.journal(3).any { "Zatrzymane" in it } && !State.view.running }
        context.startForegroundService(SwitchService.intent(context))
        waitFor(40, "the second start works") { State.view.wifi.pageMs != null }
    }

    /** scripts/emulator-test.sh slows the Wi-Fi down for a while when it sees the first line in the log. */
    @Test fun slowWifiIsLeftUntilItRecovers() {
        if (InstrumentationRegistry.getArguments().getString("slow") == null) return
        android.util.Log.i("LepszaSiecTest", "SLOW")
        waitFor(150, "slow Wi-Fi is left") { State.view.using == Link.CELL }
        SystemClock.sleep(20_000)
        assertTrue("it stays on mobile data", State.view.using == Link.CELL)
        android.util.Log.i("LepszaSiecTest", "NORMAL")
        waitFor(300, "Wi-Fi is used again") { State.view.using == Link.WIFI }
    }

    private fun waitFor(seconds: Int, what: String, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + seconds * 1000
        while (!condition()) {
            if (SystemClock.elapsedRealtime() > end) throw AssertionError("Not in $seconds s: $what\n${State.view}\n${State.journal().joinToString("\n")}")
            SystemClock.sleep(200)
        }
    }
}
