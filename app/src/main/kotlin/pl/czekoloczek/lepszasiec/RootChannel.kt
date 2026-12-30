package pl.czekoloczek.lepszasiec

import android.content.Context
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread

/** The app's end of [Helper]. Callbacks come on a background thread. */
class RootChannel(context: Context, private val onLine: (String) -> Unit, private val onEnd: (String) -> Unit) : Closeable {
    private val streams: Streams
    @Volatile private var closed = false

    class Streams(val toHelper: OutputStream, val fromHelper: InputStream, val errors: InputStream?)

    init {
        val command = "env CLASSPATH=${context.applicationInfo.sourceDir} " +
            "app_process /system/bin --nice-name=lepszasiec ${Helper::class.java.name}"
        streams = launcher(command)
        val errors = StringBuilder()
        streams.errors?.let { stream ->
            thread(name = "root-errors") {
                runCatching { stream.bufferedReader().forEachLine { if (errors.length < 600) errors.append(it).append(' ') } }
            }
        }
        thread(name = "root-lines") {
            runCatching { BufferedReader(streams.fromHelper.reader()).forEachLine(onLine) }
            Thread.sleep(200)
            if (!closed) onEnd(errors.toString().trim())
        }
    }

    @Synchronized fun send(line: String): Boolean = runCatching {
        streams.toHelper.write("$line\n".toByteArray())
        streams.toHelper.flush()
    }.isSuccess

    /** Ending the input is what makes the helper put everything back. */
    override fun close() {
        closed = true
        runCatching { streams.toHelper.close() }
    }

    companion object {
        /** Tests replace it, because an emulator has no su for apps. */
        var launcher: (String) -> Streams = { command ->
            val process = ProcessBuilder("su", "-c", command).start()
            Streams(process.outputStream, process.inputStream, process.errorStream)
        }
    }
}
