package xyz.wraithnet.phantom.service

import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Real shell UID socket IO. UiAutomation Runtime.exec does not parse shell quoting. */
internal object ShellSocketProbe {
    fun exchange(host: String, port: Int, payload: ByteArray, udp: Boolean = false,
        timeoutSeconds: Int = 3, maxResponseBytes: Int = 64 * 1024): ByteArray {
        require(maxResponseBytes in 1..2 * 1024 * 1024)
        require(host.isNotEmpty() && host.all { it in "0123456789abcdefABCDEF:." })
        require(port in 1..65535 && timeoutSeconds in 1..8)
        // toybox replaces -W with -q after stdin EOF; omitted -q becomes an
        // infinite UDP wait. A separate timeout bounds the whole child process.
        val hardSeconds = timeoutSeconds * 2 + 2
        val command = "toybox timeout -s KILL $hardSeconds toybox nc ${if (udp) "-u " else ""}" +
            "-w $timeoutSeconds -W $timeoutSeconds -q $timeoutSeconds $host $port"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (Build.VERSION.SDK_INT >= 31) {
            // argv is a plain program and fixed numeric arguments. The exact
            // binary payload goes to stdin, never into a quoted sh -c string.
            val streams = instrumentation.uiAutomation.executeShellCommandRw(command)
            val input = ParcelFileDescriptor.AutoCloseOutputStream(streams[1])
            val closer = Executors.newSingleThreadScheduledExecutor { task ->
                Thread(task, "phantom-probe-stdin").apply { isDaemon = true }
            }
            try {
                input.write(payload)
                input.flush()
                // Allow the response window before FIN, but ALWAYS close our
                // writer independently of stdout EOF. Android's UiAutomation
                // cleanup joins its stdin copier before closing the stdout
                // PFD; waiting for EOF with stdin open deadlocks that cleanup.
                closer.schedule(Runnable { runCatching { input.close() } },
                    timeoutSeconds + 1L, TimeUnit.SECONDS)
                return readBounded(streams[0], hardSeconds + 1, maxResponseBytes)
            } finally {
                runCatching { input.close() }
                closer.shutdownNow()
                streams.forEach { runCatching { it.close() } }
                check(closer.awaitTermination(1, TimeUnit.SECONDS)) { "Shell stdin closer did not retire" }
            }
        }
        // The public read/write UiAutomation API starts at 31. Older test
        // devices can read this disposable app-owned external script as shell;
        // no debug component or permission bypass is added to the application.
        val directory = requireNotNull(instrumentation.targetContext.getExternalFilesDir("native-probes"))
        val script = File.createTempFile("socket-", ".sh", directory)
        return try {
            val escaped = payload.joinToString("") { "\\%03o".format(it.toInt() and 255) }
            script.writeText("{ printf '$escaped'; sleep ${timeoutSeconds + 1}; } | $command\n")
            readBounded(instrumentation.uiAutomation.executeShellCommand("sh ${script.absolutePath}"),
                hardSeconds + 1, maxResponseBytes)
        } finally { script.delete() }
    }

    private fun readBounded(pipe: ParcelFileDescriptor, timeoutSeconds: Int, maxResponseBytes: Int): ByteArray = pipe.use {
        val descriptor = pipe.fileDescriptor
        val poll = StructPollfd().apply {
            fd = descriptor
            events = (OsConstants.POLLIN or OsConstants.POLLHUP).toShort()
        }
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        val deadline = SystemClock.elapsedRealtime() + timeoutSeconds * 1000L
        while (SystemClock.elapsedRealtime() < deadline) {
            val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
            val ready = try { Os.poll(arrayOf(poll), remaining.coerceAtMost(1000L).toInt()) }
                catch (error: ErrnoException) {
                    if (error.errno == OsConstants.EINTR) continue else throw error
                }
            if (ready == 0) continue
            val count = Os.read(descriptor, buffer, 0, buffer.size)
            if (count == 0) return@use result.toByteArray()
            check(result.size() + count <= maxResponseBytes) { "Unexpectedly large shell socket response" }
            result.write(buffer, 0, count)
        }
        error("Shell socket command exceeded its finite deadline")
    }
}
