package io.github.hypercar.iap2

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

private const val GRACE_MS = 60_000L
private fun randomDeviceUuid() = UUID.randomUUID().toString().uppercase(Locale.ROOT)

internal object Iap2DeviceUuid {
    val value = randomDeviceUuid() // Existing identity policy for non-BMW profiles.
    private var store = Iap2DeviceUuidStore()

    fun init(context: Context) {
        val file = AtomicFile(File(context.noBackupFilesDir, "bmw-iap2-device-uuid"))
        val boot by lazy {
            try { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }
            catch (_: SecurityException) { -1 }
        }
        store = Iap2DeviceUuidStore(
            now = SystemClock::elapsedRealtime, pid = Process.myPid(), bootCount = { boot },
            read = {
                try {
                    file.openRead().use { input ->
                        if (input.channel.size() in 1..160) input.readBytes().decodeToString() else null
                    }
                } catch (_: IOException) { null }
            },
            write = { record ->
                try {
                    val out = file.startWrite()
                    try {
                        out.write(record.encodeToByteArray())
                        file.finishWrite(out)
                    } catch (error: IOException) {
                        file.failWrite(out)
                    }
                } catch (_: IOException) { /* The live links still share their in-memory UUID. */ }
            },
            exitAgeMs = { pid ->
                // A killed process cannot record its last socket closing.
                val manager = context.getSystemService(ActivityManager::class.java)
                val exit = try {
                    manager?.getHistoricalProcessExitReasons(context.packageName, pid, 1)?.firstOrNull()
                } catch (_: SecurityException) { null }
                exit?.takeIf { it.pid == pid && it.processName == Application.getProcessName() }
                    ?.let { System.currentTimeMillis() - it.timestamp }
            }
        )
    }

    fun link(profileId: String) = if (profileId.startsWith("bmw_")) store.link() else null

    fun greetingParameters(link: Iap2DeviceUuidStore.Link?, transport: String, log: (String) -> Unit): ByteArray {
        val uuid = link?.connect() ?: value
        if (link != null) {
            val fingerprint = MessageDigest.getInstance("SHA-256").digest(uuid.encodeToByteArray())
                .take(8).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            log("IAP2-ID: prepare=0x4e0c transport=$transport uuid_scope=connection uuid_fingerprint=$fingerprint")
        }
        return Iap2Csm.string(0, uuid)
    }
}

/** One UUID across overlapping BMW iAP2 transports and the first minute after the last one closes. */
internal class Iap2DeviceUuidStore(
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val randomUuid: () -> String = ::randomDeviceUuid,
    private val bootCount: () -> Int = { -1 },
    private val pid: Int = 1,
    private val read: () -> String? = { null },
    private val write: (String) -> Unit = {},
    private val exitAgeMs: (Int) -> Long? = { null },
) {
    private var uuid: String? = null
    private var connected = 0
    private var disconnectedAt = 0L

    inner class Link internal constructor() {
        private var held: String? = null
        fun connect(): String = synchronized(this@Iap2DeviceUuidStore) {
            held ?: acquire().also { held = it }
        }

        fun close() = synchronized(this@Iap2DeviceUuidStore) {
            if (held != null) {
                held = null
                if (--connected == 0) {
                    disconnectedAt = now()
                    save(0, disconnectedAt)
                }
            }
        }
    }

    fun link() = Link()

    private fun acquire(): String {
        if (connected == 0) {
            val time = now()
            uuid = when {
                uuid == null -> restore(time) ?: randomUuid()
                time - disconnectedAt !in 0 until GRACE_MS -> randomUuid()
                else -> uuid
            }
            save(pid, time)
        }
        connected++
        return checkNotNull(uuid)
    }

    private fun save(ownerPid: Int, time: Long) {
        val boot = bootCount()
        if (boot >= 0) write("$uuid $boot $ownerPid $time")
    }

    private fun restore(time: Long): String? {
        // The old install-wide file had only a UUID and cannot establish a disconnect time.
        val fields = read()?.split(' ') ?: return null
        val boot = bootCount()
        if (fields.size != 4 || boot < 0 || fields[1].toIntOrNull() != boot) return null
        val ownerPid = fields[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val recorded = fields[3].toLongOrNull()?.takeIf { it in 0..time } ?: return null
        val elapsed = time - recorded
        // A recent open also bounds the disconnect age when Android has no exit record.
        val age = if (ownerPid == 0 || elapsed < GRACE_MS) elapsed
            else exitAgeMs(ownerPid)?.takeIf { it in 0..elapsed } ?: return null
        if (age !in 0 until GRACE_MS) return null
        return fields[0].takeIf { runCatching { UUID.fromString(it).toString().equals(it, true) }.getOrDefault(false) }
    }
}
