package xyz.wraithnet.phantom.service

import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

/** Real shell UID socket IO. UiAutomation Runtime.exec does not parse shell quoting. */
internal object ShellSocketProbe {
    fun exchange(host: String, port: Int, payload: ByteArray, udp: Boolean = false,
        timeoutSeconds: Int = 3): ByteArray {
        require(host.isNotEmpty() && host.all { it in "0123456789abcdefABCDEF:." })
        require(port in 1..65535 && timeoutSeconds in 1..8)
        val command = "toybox nc ${if (udp) "-u " else ""}-w $timeoutSeconds -W $timeoutSeconds $host $port"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (Build.VERSION.SDK_INT >= 31) {
            // argv is a plain program and fixed numeric arguments. The exact
            // binary payload goes to stdin, never into a quoted sh -c string.
            val streams = instrumentation.uiAutomation.executeShellCommandRw(command)
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(streams[1]).use { it.write(payload) }
                return ParcelFileDescriptor.AutoCloseInputStream(streams[0]).use { it.readBytes() }
            } finally { streams.forEach { runCatching { it.close() } } }
        }
        // The public read/write UiAutomation API starts at 31. Older test
        // devices can read this disposable app-owned external script as shell;
        // no debug component or permission bypass is added to the application.
        val directory = requireNotNull(instrumentation.targetContext.getExternalFilesDir("native-probes"))
        val script = File.createTempFile("socket-", ".sh", directory)
        return try {
            val escaped = payload.joinToString("") { "\\%03o".format(it.toInt() and 255) }
            script.writeText("printf '$escaped' | $command\n")
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation
                .executeShellCommand("sh ${script.absolutePath}")).use { it.readBytes() }
        } finally { script.delete() }
    }
}
