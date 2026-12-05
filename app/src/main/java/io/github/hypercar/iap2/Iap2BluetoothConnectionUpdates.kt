package io.github.hypercar.iap2

internal data class Iap2BluetoothProfiles(val hfp: Boolean, val a2dp: Boolean, val pbap: Boolean = false) {
    fun withConfirmedPbap(connected: Boolean?): Iap2BluetoothProfiles? = connected?.let { copy(pbap = it) }
}

internal data class Iap2BluetoothProfileSample(val generation: Long, val profiles: Iap2BluetoothProfiles, val expiresAt: Long) {
    fun forGeneration(expected: Long, nowNanos: Long): Iap2BluetoothProfiles? =
        profiles.takeIf { generation == expected && nowNanos < expiresAt }
}

internal data class Iap2PbapProfileSample(val generation: Long, val expiresAt: Long, val connected: Boolean,
                                       val current: () -> Boolean = { true }) {
    fun forGeneration(expected: Long, nowNanos: Long): Boolean? =
        connected.takeIf { generation == expected && nowNanos < expiresAt && current() }
}

/** Accessory Interface Specification R32 §31.2 and Tables 95-43/44. */
internal class Iap2BluetoothConnectionUpdates(
    private val receiver: String?,
    private val profiles: (Long) -> Iap2BluetoothProfiles?,
    private val requireConfirmedProfiles: Boolean,
) {
    private data class Reply(
        val frame: Iap2Csm.Frame,
        val component: Int,
        val sample: Iap2BluetoothProfiles,
        val snapshotRequest: Long,
    )

    @Volatile private var generation = 0L
    @Volatile private var liveComponent: Int? = null
    private var supported = false
    private val requested = linkedSetOf<Int>()
    @Volatile private var inFlight: Reply? = null
    private var lastWritten: Iap2BluetoothProfiles? = null
    private var snapshotRequest = 0L
    private var writtenSnapshotRequest = 0L
    @Volatile var samplingGeneration: Long? = null
        private set

    fun identify(supported: Boolean, components: Map<Int, String>) {
        if (this.supported != supported) {
            stop()
            this.supported = supported
        }
        val matching = components.entries.singleOrNull { it.value.equals(receiver, ignoreCase = true) }?.key
        if (liveComponent != matching) {
            generation++
            liveComponent = matching
            inFlight = null
            lastWritten = null
            samplingGeneration = generation.takeIf { matching != null && matching in requested }
        }
    }

    fun stop() {
        generation++
        requested.clear()
        inFlight = null
        lastWritten = null
        snapshotRequest = 0L
        writtenSnapshotRequest = 0L
        samplingGeneration = null
    }

    private fun components(body: ByteArray): List<Int>? {
        val fields = Iap2Csm.parseParams(body)
        if (fields.size > 32 || fields.size * 6 != body.size ||
            fields.any { it.id != 0 || it.value.size != 2 }) return null
        return fields.map { ((it.value[0].toInt() and 255) shl 8) or (it.value[1].toInt() and 255) }
    }

    fun start(body: ByteArray): Boolean {
        if (!supported) return false
        val components = components(body)?.takeIf { it.isNotEmpty() } ?: return false
        requested.addAll(components.distinct().filterNot { it in requested }.take(32 - requested.size))
        val component = liveComponent
        if (component != null && component in requested) {
            samplingGeneration = generation
            if (component in components) snapshotRequest++
        }
        return true
    }

    fun stop(body: ByteArray): Boolean {
        if (components(body) == null) return false
        stop()
        return true
    }

    fun drain(): List<Iap2Csm.Frame> {
        if (!requireConfirmedProfiles) {
            val replies = requested.map { reply(it, byteArrayOf()) }
            requested.clear()
            return replies
        }
        val component = liveComponent ?: return emptyList()
        val sampleGeneration = samplingGeneration ?: return emptyList()
        if (inFlight != null) return emptyList()
        // An empty group means no connected profiles. Wait for a confirmed sample.
        val sample = profiles(sampleGeneration) ?: return emptyList()
        if (sample == lastWritten && snapshotRequest == writtenSnapshotRequest) return emptyList()
        val frame = reply(component, flag(0, sample.hfp) + flag(1, sample.pbap) + flag(4, sample.a2dp))
        inFlight = Reply(frame, component, sample, snapshotRequest)
        return listOf(frame)
    }

    fun guard(frame: Iap2Csm.Frame): Iap2QueuedControl {
        val expectedGeneration = generation
        val reply = inFlight?.takeIf { it.frame === frame }
            ?: return Iap2QueuedControl(frame, canStart = { generation == expectedGeneration })
        val current = {
            generation == expectedGeneration && inFlight === reply &&
                liveComponent == reply.component && profiles(expectedGeneration) == reply.sample
        }
        return Iap2QueuedControl(frame, canStart = current, liveSourceAllowsFirstWrite = current,
            onWritten = {
                if (inFlight === reply) {
                    lastWritten = reply.sample
                    writtenSnapshotRequest = reply.snapshotRequest
                    inFlight = null
                }
            },
            onDiscarded = { if (inFlight === reply) inFlight = null })
    }

    private fun reply(component: Int, flags: ByteArray) = Iap2Csm.Frame(
        Iap2MessageIds.BLUETOOTH_CONNECTION_UPDATE, Iap2Csm.u16(0, component) + Iap2Csm.param(1, flags),
    )

    private fun flag(id: Int, connected: Boolean) = if (connected) Iap2Csm.param(id, byteArrayOf()) else byteArrayOf()
}
