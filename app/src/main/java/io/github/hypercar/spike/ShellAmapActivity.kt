package io.github.hypercar.spike

import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.ResultReceiver
import java.io.File
import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The same ActivityManager command as `am start`, with no separate launcher process. */
internal object ShellAmapActivity {
    private val command by lazy {
        IBinder::class.java.getMethod("shellCommand", FileDescriptor::class.java, FileDescriptor::class.java,
            FileDescriptor::class.java, Array<String>::class.java, Class.forName("android.os.ShellCallback"),
            ResultReceiver::class.java)
    }

    fun start(args: Array<String>, current: () -> Boolean): String {
        val activity = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "activity") as? IBinder ?: return "ERR ActivityManager unavailable"
        val method = command
        val finished = CountDownLatch(1)
        var exit = -1
        val result = object : ResultReceiver(null) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                exit = resultCode
                finished.countDown()
            }
        }
        val (readEnd, writeEnd) = ParcelFileDescriptor.createPipe()
        ParcelFileDescriptor.AutoCloseInputStream(readEnd).bufferedReader().use { output ->
            writeEnd.use { writer ->
                ParcelFileDescriptor.open(File("/dev/null"), ParcelFileDescriptor.MODE_READ_ONLY).use { input ->
                    if (!current()) return "SKIP map activity request retired"
                    method.invoke(activity, input.fileDescriptor, writer.fileDescriptor, writer.fileDescriptor,
                        args, null, result)
                    if (!finished.await(1, TimeUnit.SECONDS)) return "ERR map activity result missing"
                }
            }
            val message = output.readText().trim()
            return if (exit == 0 && !message.contains("Error", ignoreCase = true)) "OK $message"
            else "ERR map activity exit=$exit $message"
        }
    }
}
