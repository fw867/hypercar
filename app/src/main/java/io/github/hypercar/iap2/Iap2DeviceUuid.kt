package io.github.hypercar.iap2

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

private fun usesPersistentUuid(profileId: String): Boolean = profileId.startsWith("bmw_")

internal object Iap2DeviceUuid {
    val value: String = UUID.randomUUID().toString().uppercase(Locale.ROOT)

    @Volatile private var store = Iap2DeviceUuidStore(null, value)

    fun init(directory: File) {
        store = Iap2DeviceUuidStore(File(directory, "bmw-iap2-device-uuid"), value)
    }

    fun greetingParameters(profileId: String, transport: String, log: (String) -> Unit): ByteArray {
        val identity = store.resolve(profileId)
        if (usesPersistentUuid(profileId)) {
            log("IAP2-ID: prepare=0x4e0c transport=$transport ${identity.diagnosticFields()}")
        }
        return identity.parameters()
    }
}

internal class Iap2DeviceUuidStore(private val file: File?, private val processUuid: String) {
    data class Identity(val value: String, val scope: String, val storage: String) {
        fun parameters(): ByteArray = Iap2Csm.string(0, value)

        fun diagnosticFields(): String {
            val fingerprint = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())
                .take(8).joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
            return "uuid_scope=$scope uuid_storage=$storage uuid_fingerprint=$fingerprint"
        }
    }

    private val processIdentity = Identity(processUuid, "process", "disabled")
    private var installationIdentity: Identity? = null

    fun resolve(profileId: String): Identity {
        if (!usesPersistentUuid(profileId) || file == null) return processIdentity
        return synchronized(this) {
            val previous = installationIdentity
            if (previous?.scope == "installation") return@synchronized previous
            loadOrSave(file, previous).also { installationIdentity = it }
        }
    }

    private fun loadOrSave(target: File, previous: Identity?): Identity = try {
        val path = target.toPath()
        val size = try { Files.size(path) } catch (_: NoSuchFileException) { null }
        val saved = if (size == 36L) Files.readAllBytes(path).decodeToString().takeIf(UUID_PATTERN::matches) else null
        when {
            saved == null -> Identity(save(target), "installation", if (size == null) "created" else "recovered")
            previous != null && previous.value != saved -> previous.copy(storage = "conflict")
            else -> Identity(saved, "installation", "loaded")
        }
    } catch (_: IOException) {
        Identity(processUuid, "persistence_failed", "unavailable")
    } catch (_: SecurityException) {
        Identity(processUuid, "persistence_failed", "unavailable")
    }

    private fun save(target: File): String {
        val temporary = File.createTempFile(target.name, ".tmp", target.parentFile)
        try {
            FileOutputStream(temporary).use { stream ->
                stream.write(processUuid.encodeToByteArray())
                stream.fd.sync()
            }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return processUuid
        } finally {
            temporary.delete()
        }
    }

    private companion object {
        val UUID_PATTERN = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
    }
}
