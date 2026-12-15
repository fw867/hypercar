package io.github.hypercar.iap2

import java.security.MessageDigest
import java.util.Base64

/** Process-local only. Raw certificates must never enter logcat, the clipboard or automatic feedback. */
internal class MfiCertificateExports {
    companion object {
        val current = MfiCertificateExports()
    }

    class Sample(private val bytes: ByteArray, private val format: String, private val stage: String,
                 val sha256: String) {
        fun appendTo(out: StringBuilder) = with(out) {
            appendLine("# MFI-CERT stage=$stage bytes=${bytes.size} sha256=$sha256")
            appendLine("-----BEGIN $format-----")
            Base64.getEncoder().encodeToString(bytes).chunked(64).forEach { appendLine(it) }
            appendLine("-----END $format-----")
        }
    }

    private val samples = linkedMapOf<String, Sample>()
    @Volatile var recording = false

    @Synchronized fun record(stage: String, bytes: ByteArray) {
        if (!recording || bytes.size !in 1..16_384) return
        val format = MfiCertificateDiagnostics(bytes).exportFormat() ?: return
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            (it.toInt() and 0xff).toString(16).padStart(2, '0')
        }
        samples.remove(hash)
        samples[hash] = Sample(bytes.copyOf(), format, stage, hash)
        if (samples.size > 3) samples.remove(samples.keys.first())
    }

    @Synchronized fun snapshot() = samples.values.toList()
    @Synchronized fun clear() = samples.clear()
}
