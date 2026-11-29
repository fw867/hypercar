package io.github.hypercar.iap2

/** Bounded, transport-local subscription replies; Start/Stop ordering survives early auth. */
internal class Iap2StatusSubscriptions(
    private val power: () -> Iap2Power = Iap2PowerSource::snapshot,
    private val log: (String) -> Unit = {},
    private val deviceName: String = "HyperCar",
    private val callState: () -> Iap2CallSample = { Iap2CallSample.Unavailable },
    private val observeCalls: (Boolean) -> Unit = {},
    private val communications: ((Set<Int>) -> Iap2Communications)? = null,
    private val wifi: Boolean = false,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val detailedCalls: Boolean = false,
    private val onWifiCallWritten: (Iap2CallState) -> Unit = {},
    private val toyotaWildlander: Boolean = false,
    private val confirmedToyotaRoute: Boolean = false,
) {
    private class CallReply(val frame: Iap2Csm.Frame, val sample: Iap2CallSample.Known,
        val report: Iap2CallReport, val previouslySent: Map<String?, Iap2CallReport>, val initial: Boolean)
    private class CommunicationsReply(val frame: Iap2Csm.Frame, val sample: Iap2CommunicationsSampler.Sample?,
        val fields: Map<Int, ByteArray>, val initial: Boolean)

    private var diagnostics = 0
    private var authenticated = false
    private val pending = linkedMapOf<Int, List<Iap2Csm.Frame>>()
    private var callStatusRequested = false
    private var requestedCallFields = emptySet<Int>()
    private val sentCalls = linkedMapOf<String?, Iap2CallReport>()
    private var callRequestedAt = 0L
    @Volatile private var callReplyInFlight: CallReply? = null
    private var firstCallSampleDeadline: Long? = null
    private var bluetoothUpdateSupported = false
    private var bluetoothUpdateGeneration = 0L
    private var powerFields = emptySet<Int>()
    private var powerRequest: Set<Int>? = null
    private var powerGeneration = 0L
    private var sourcePower = emptyMap<Int, Int>()
    private val reportedSourcePower = mutableMapOf<Int, Int>()
    private var lastPower: Iap2Power? = null
    private var nextPowerSampleAt = 0L
    private var communicationsRequested: Set<Int>? = null
    private val communicationsSampler = Iap2CommunicationsSampler(
        read = { Iap2CommunicationsSource.snapshot(it, detailedCalls) })
    @Volatile private var communicationsReply: CommunicationsReply? = null
    private val lastCommunicationsFields = mutableMapOf<Int, ByteArray>()
    private var lastCommunicationsSimRevision: Long? = null
    private var nextCommunicationsSampleAt = 0L
    val isAuthenticated: Boolean get() = authenticated
    fun authenticated() {
        authenticated = true
        observeCalls(callStatusRequested)
    }
    fun restartLink() {
        pending.clear()
        declareBluetoothUpdateSupport(false)
        clearCallSubscription()
        clearPowerSubscription()
        sourcePower = emptyMap()
        clearCommunicationsSubscription()
    }
    private var separatePowerUpdates = false
    private var mgu = false
    @Volatile private var suppressLibraryUpdates = wifi && toyotaWildlander && confirmedToyotaRoute
    private var libraryDiagnostics = 0

    fun identify(model: String?, manufacturer: String?) {
        val bmw = manufacturer.equals("BMW Group", ignoreCase = true)
        separatePowerUpdates = bmw && model.equals("MGU-55-BMW", ignoreCase = true)
        mgu = bmw && (model.equals("MGU", ignoreCase = true) || model?.startsWith("MGU-", ignoreCase = true) == true)
    }

    fun identifyLibraryPeer(peer: Iap2Messages.Identification) {
        if (!wifi || !toyotaWildlander) return
        if (!ToyotaLibraryIdentity.valid(peer) || ToyotaLibraryIdentity.conflicts(peer)) {
            traceLibrary("identity_update=ignored_conflict confirmed=$suppressLibraryUpdates")
            return
        }
        if (ToyotaLibraryIdentity.confirms(peer)) {
            suppressLibraryUpdates = true
            pending.remove(0x4c03)
        }
        traceLibrary("identity_update=accepted confirmed=$suppressLibraryUpdates")
    }

    fun reset() {
        authenticated = false
        identify(null, null)
        suppressLibraryUpdates = wifi && toyotaWildlander && confirmedToyotaRoute
        restartLink()
    }

    private fun traceLibrary(message: String) {
        if (wifi && toyotaWildlander && libraryDiagnostics < 24) {
            libraryDiagnostics++
            log("IAP2-LIBRARY: $message")
        }
    }

    fun declareBluetoothUpdateSupport(supported: Boolean) {
        if (bluetoothUpdateSupported == supported) return
        bluetoothUpdateSupported = supported
        stopBluetoothUpdates()
    }

    private fun stopBluetoothUpdates() {
        bluetoothUpdateGeneration++
        pending.remove(Iap2MessageIds.START_BLUETOOTH_CONNECTION_UPDATES)
    }

    private fun bluetoothComponents(body: ByteArray): List<Iap2Csm.Param>? =
        Iap2Csm.parseParams(body).takeIf { fields ->
            fields.size <= 32 && fields.size * 6 == body.size && fields.all { it.id == 0 && it.value.size == 2 }
        }

    fun handle(frame: Iap2Csm.Frame): Boolean {
        val stop = when (frame.messageId) {
            Iap2MessageIds.STOP_BLUETOOTH_CONNECTION_UPDATES -> {
                if (!wifi) return false
                if (bluetoothComponents(frame.body) != null) stopBluetoothUpdates()
                return true
            }
            0x4c02 -> if (frame.body.isEmpty()) 0x4c00 else return true
            Iap2MessageIds.STOP_CALL_STATE_UPDATES -> {
                if (frame.body.isNotEmpty()) return true
                clearCallSubscription()
                Iap2MessageIds.START_CALL_STATE_UPDATES
            }
            0x4159 -> {
                if (frame.body.isNotEmpty()) return true
                clearCommunicationsSubscription()
                0x4157
            }
            0x4172 -> 0x4170
            0xae02 -> {
                if (frame.body.isNotEmpty()) return true
                clearPowerSubscription()
                pending.remove(0xae03)
                0xae00
            }
            0xad02 -> if (frame.body.isEmpty()) 0xad00 else return true
            else -> null
        }
        if (stop != null) { pending.remove(stop); return true }
        val replies = when (frame.messageId) {
            Iap2MessageIds.START_BLUETOOTH_CONNECTION_UPDATES -> {
                if (!wifi) return false
                if (!bluetoothUpdateSupported) return true
                val fields = bluetoothComponents(frame.body)?.takeIf { it.isNotEmpty() } ?: return true
                val previous = pending[frame.messageId].orEmpty()
                (previous + fields.distinct().map {
                    Iap2Csm.Frame(Iap2MessageIds.BLUETOOTH_CONNECTION_UPDATE,
                        Iap2Csm.param(0, it.value) + Iap2Csm.param(1, byteArrayOf()))
                }).distinctBy { it.body.asList() }.take(32)
            }
            0x4c00 -> {
                if (frame.body.isNotEmpty()) {
                    traceLibrary("rx=0x4c00 invalid_body")
                    return true
                }
                traceLibrary("rx=0x4c00 planned_reply=0x4c01")
                listOf(Iap2MediaLibrary.information(deviceName))
            }
            0x4c03, 0x4c05 -> {
                val fields = Iap2Csm.parseParams(frame.body)
                if (fields.sumOf { it.value.size + 4 } != frame.body.size || !Iap2MediaLibrary.matches(fields)) {
                    traceLibrary("rx=0x${frame.messageId.toString(16)} invalid_body_or_library")
                    return true
                }
                if (frame.messageId == 0x4c05) {
                    pending.remove(0x4c03)
                    traceLibrary("rx=0x4c05 stopped")
                    return true
                }
                if (suppressLibraryUpdates) {
                    traceLibrary("rx=0x4c03 reply=0x4c04 suppressed=issue171")
                    return true
                }
                Iap2MediaLibrary.updates(fields).also { traceLibrary("rx=0x4c03 planned_reply=0x4c04 count=${it.size}") }
            }
            Iap2MessageIds.START_CALL_STATE_UPDATES -> {
                val fields = Iap2Csm.parseParams(frame.body)
                if (fields.sumOf { it.value.size + Iap2Csm.PARAM_HEADER_BYTES } != frame.body.size ||
                    fields.any { it.value.isNotEmpty() }) return true
                if (wifi) {
                    clearCallSubscription()
                    callRequestedAt = clock()
                }
                callStatusRequested = fields.isEmpty() || fields.any { it.id == 2 }
                requestedCallFields = if (detailedCalls) fields.map { it.id }.toSet() else emptySet()
                sentCalls.clear()
                firstCallSampleDeadline = null
                observeCalls(authenticated && callStatusRequested)
                emptyList() // Keep initial-response order and sample the current state at drain time.
            }
            0x4157 -> {
                val fields = Iap2Csm.parseParams(frame.body)
                if (fields.sumOf { it.value.size + 4 } != frame.body.size) {
                    if (diagnostics++ < 64) log("IAP2-COMMS: malformed 0x4157 ignored")
                    return true
                }
                clearCommunicationsSubscription()
                communicationsRequested = fields.map { it.id }.toSet()
                emptyList()
            }
            0x4170 -> {
                val fields = Iap2Csm.parseParams(frame.body)
                if (fields.sumOf { it.value.size + 4 } != frame.body.size) {
                    if (diagnostics++ < 64) log("IAP2-LIST: malformed 0x4170 ignored")
                    return true
                }
                // Successful box firmware 0x61824..0x61868 uses presence of request
                // fields 1/6 to emit u8 fields 0/5. It never fabricates counters 2/7.
                val requested = fields.map { it.id }.toSet()
                val body = (if (1 in requested) Iap2Csm.u8(0,0) else byteArrayOf()) +
                    (if (6 in requested) Iap2Csm.u8(5,0) else byteArrayOf())
                if (diagnostics++ < 64) log("IAP2-LIST: 0x4170 fields=${requested.take(32)} -> 0x4171 fields=${Iap2Csm.parseParams(body).map { it.id }} body_bytes=${body.size}; box-compatible, no list records")
                listOf(Iap2Csm.Frame(0x4171, body)) // Box also returns an empty frame if neither field was requested.
            }
            0xae00 -> {
                val fields = Iap2Csm.parseParams(frame.body)
                if (fields.sumOf { it.value.size + 4 } != frame.body.size || fields.any { it.value.isNotEmpty() }) return true
                val requested = fields.map { it.id }.toSet()
                if (wifi && requested == powerRequest) return true
                clearPowerSubscription()
                powerRequest = requested
                powerFields = requested.filterTo(mutableSetOf()) { it in 4..6 }
                emptyList()
            }
            0xae03 -> {
                if (!wifi) return false
                val fields = Iap2Csm.parseParams(frame.body)
                if (fields.sumOf { it.value.size + 4 } != frame.body.size) return true
                val byId = fields.groupBy { it.id }
                val values = buildMap {
                    byId[0]?.singleOrNull()?.value?.takeIf { it.size == 2 }?.let {
                        put(0, (((it[0].toInt() and 255) shl 8) or (it[1].toInt() and 255)).coerceAtMost(1500))
                    }
                    byId[1]?.singleOrNull()?.value?.singleOrNull()?.toInt()?.takeIf { it in 0..1 }?.let {
                        put(1, it)
                    }
                }
                sourcePower += values
                if (powerRequest?.any { it in values } != true) return true
                emptyList()
            }
            0xad00 -> {
                if (!validAppDiscoveryRequest(frame.body)) return true
                emptyList() // Choose the reply after the peer identifies itself.
            }
            else -> return false
        }
        // A single pending response set per request family until the transport can send.
        pending[frame.messageId] = replies
        return true
    }
    fun drain(nowMillis: Long = clock(), bluetoothReady: Boolean = true): List<Iap2Csm.Frame> {
        if (!authenticated) return emptyList()
        val callStart = Iap2MessageIds.START_CALL_STATE_UPDATES
        val sample = if (callStatusRequested) callState() else Iap2CallSample.Unavailable
        val known = (sample as? Iap2CallSample.Known)?.takeIf {
            !wifi || (callReplyInFlight == null && it.startedAt?.let { start ->
                start >= callRequestedAt && clock() < it.writeDeadline
            } == true)
        }
        val currentCalls = known?.reports()
        val initialCallReply = callStart in pending
        val awaitingFirstSample = initialCallReply && currentCalls == null && if (wifi) {
            callStatusRequested
        } else if (mgu) {
            callStatusRequested && waitForFirstCallSample(nowMillis)
        } else sample == Iap2CallSample.Pending
        val reportedCall = when {
            currentCalls != null -> nextIap2CallReport(currentCalls, sentCalls, initialCallReply)
            !wifi && !mgu && initialCallReply && !awaitingFirstSample -> Iap2CallReport(Iap2CallState.DISCONNECTED)
            else -> null
        }
        val callReply = reportedCall?.let {
            val frame = Iap2Csm.Frame(Iap2MessageIds.CALL_STATE_UPDATE, it.wireBody(requestedCallFields))
            if (wifi) callReplyInFlight = CallReply(frame, checkNotNull(known), it, sentCalls.toMap(), initialCallReply)
            else rememberCall(it, currentCalls.orEmpty())
            frame
        }
        val initialCommunicationsReply = 0x4157 in pending
        val initialPowerReply = 0xae00 in pending
        return buildList {
            for ((id, frames) in pending) {
                when (id) {
                    callStart -> callReply?.let(::add)
                    0x4157 -> communicationsRequested?.let {
                        communicationsUpdate(it, nowMillis, initial = true)?.let(::add)
                    }
                    // BMW carplay maps status 0 to unsupported and 1 to explicit user refusal.
                    0xad00 -> add(Iap2Csm.Frame(0xad01, Iap2Csm.u8(0, if (mgu) 0 else 1)))
                    0xae00 -> addAll(powerUpdates(nowMillis, initial = true))
                    0xae03 -> if (!initialPowerReply) addAll(powerReplies(sourcePowerUpdates()))
                    Iap2MessageIds.START_BLUETOOTH_CONNECTION_UPDATES -> if (bluetoothReady) addAll(frames)
                    else -> addAll(frames)
                }
            }
            if (!initialCallReply) callReply?.let(::add)
            if (!initialPowerReply && mgu && powerFields.isNotEmpty() && nowMillis >= nextPowerSampleAt) {
                addAll(powerUpdates(nowMillis, initial = false))
            }
            val requested = communicationsRequested
            if (!initialCommunicationsReply && mgu && requested != null &&
                communicationsSamplingFields(requested).any { it in Iap2CommunicationsSampler.liveFields } &&
                nowMillis >= nextCommunicationsSampleAt) {
                communicationsUpdate(requested, nowMillis, initial = false)?.let(::add)
            }
            val deferredBluetooth = pending[Iap2MessageIds.START_BLUETOOTH_CONNECTION_UPDATES].takeUnless { bluetoothReady }
            pending.clear()
            if (deferredBluetooth != null) pending[Iap2MessageIds.START_BLUETOOTH_CONNECTION_UPDATES] = deferredBluetooth
            if (!mgu) communicationsRequested = null
            if (awaitingFirstSample) pending[callStart] = emptyList() else firstCallSampleDeadline = null
        }
    }

    fun guardWifiReply(frame: Iap2Csm.Frame): Iap2QueuedControl? = when (frame.messageId) {
        0x4c04 -> if (wifi && toyotaWildlander) {
            val allowed = { !suppressLibraryUpdates }
            Iap2QueuedControl(frame, canStart = allowed, liveSourceAllowsFirstWrite = allowed)
        } else null
        0x4158 -> {
            val reply = checkNotNull(communicationsReply?.takeIf { it.frame === frame })
            val current = {
                communicationsReply === reply && (reply.sample == null || communicationsSampler.isCurrent(reply.sample))
            }
            Iap2QueuedControl(frame, canStart = current, liveSourceAllowsFirstWrite = current,
                firstWriteDeadline = reply.sample?.validUntil ?: 0,
                onWritten = {
                    if (communicationsReply === reply) {
                        lastCommunicationsFields.putAll(reply.fields)
                        reply.sample?.simRevision?.let { lastCommunicationsSimRevision = it }
                        communicationsReply = null
                    }
                },
                onDiscarded = {
                    if (communicationsReply === reply) {
                        communicationsReply = null
                        nextCommunicationsSampleAt = 0
                        if (reply.initial) pending[0x4157] = emptyList()
                    }
                })
        }
        Iap2MessageIds.CALL_STATE_UPDATE -> {
            val reply = checkNotNull(callReplyInFlight?.takeIf { it.frame === frame })
            val current = {
                val reports = (callState() as? Iap2CallSample.Known)?.reports()
                callReplyInFlight === reply && clock() < reply.sample.writeDeadline &&
                    reports != null && nextIap2CallReport(reports, reply.previouslySent, reply.initial) == reply.report
            }
            Iap2QueuedControl(frame,
                canStart = current,
                liveSourceAllowsFirstWrite = current,
                onWritten = {
                    if (callReplyInFlight === reply) {
                        rememberCall(reply.report, reply.sample.reports())
                        callReplyInFlight = null
                        onWifiCallWritten(reply.report.state)
                    }
                },
                onDiscarded = { if (callReplyInFlight === reply) callReplyInFlight = null },
                firstWriteDeadline = reply.sample.writeDeadline,
            )
        }
        Iap2MessageIds.POWER_UPDATE -> {
            val generation = powerGeneration
            Iap2QueuedControl(frame, canStart = { generation == powerGeneration })
        }
        Iap2MessageIds.BLUETOOTH_CONNECTION_UPDATE -> {
            val generation = bluetoothUpdateGeneration
            Iap2QueuedControl(frame, canStart = { bluetoothUpdateSupported && generation == bluetoothUpdateGeneration })
        }
        else -> null
    }

    private fun waitForFirstCallSample(nowMillis: Long): Boolean {
        val deadline = firstCallSampleDeadline ?: (nowMillis + CALL_FIRST_SAMPLE_MILLIS)
        firstCallSampleDeadline = deadline
        return nowMillis < deadline
    }

    private fun validAppDiscoveryRequest(body: ByteArray): Boolean {
        val fields = Iap2Csm.parseParams(body)
        if (fields.sumOf { it.value.size + Iap2Csm.PARAM_HEADER_BYTES } != body.size) return false
        return fields.all { field ->
            when (field.id) {
                0, 3 -> {
                    val selectors = Iap2Csm.parseParams(field.value)
                    selectors.all { it.value.isEmpty() } &&
                        field.value.size == selectors.size * Iap2Csm.PARAM_HEADER_BYTES
                }
                1, 2, 4 -> field.value.size == 2
                else -> true
            }
        }
    }

    private fun powerUpdates(nowMillis: Long, initial: Boolean): List<Iap2Csm.Frame> {
        val snapshot = if (powerFields.isEmpty()) Iap2Power() else power()
        val previous = lastPower
        val values = (if (initial) sourcePowerUpdates() else emptyList()) + snapshot.fields(powerFields, previous)
        lastPower = Iap2Power(
            snapshot.externalCharger ?: previous?.externalCharger,
            snapshot.chargingState ?: previous?.chargingState,
            snapshot.level ?: previous?.level,
        )
        nextPowerSampleAt = nowMillis + POWER_SAMPLE_INTERVAL_MILLIS
        val emptyInitialReply = initial && (!wifi || powerRequest.orEmpty().none { it in 0..1 } ||
            powerFields.isNotEmpty())
        return powerReplies(values, emptyInitialReply)
    }

    private fun powerReplies(values: List<ByteArray>, emptyReply: Boolean = false): List<Iap2Csm.Frame> {
        // MGU-55 on both transports expects one message per available field.
        if (separatePowerUpdates) return values.map { Iap2Csm.Frame(0xae01, it) }
        if (values.isEmpty() && !emptyReply) return emptyList()
        return listOf(Iap2Csm.Frame(0xae01, values.fold(byteArrayOf()) { body, value -> body + value }))
    }

    private fun clearPowerSubscription() {
        powerGeneration++
        powerRequest = null
        powerFields = emptySet()
        lastPower = null
        nextPowerSampleAt = 0L
        reportedSourcePower.clear()
    }

    private fun sourcePowerUpdates(): List<ByteArray> {
        val requested = powerRequest ?: return emptyList()
        return sourcePower.filter { (id, value) -> id in requested && reportedSourcePower[id] != value }
            .map { (id, value) ->
                reportedSourcePower[id] = value
                if (id == 0) Iap2Csm.u16(id, value) else Iap2Csm.u8(id, value)
            }
    }

    private fun communicationsUpdate(requested: Set<Int>, nowMillis: Long, initial: Boolean): Iap2Csm.Frame? {
        if (wifi && communicationsReply != null) return null
        val sample = if (mgu && communications == null) {
            communicationsSampler.snapshotForReply(communicationsSamplingFields(requested))
        } else null
        val samples = if (mgu) communications?.invoke(requested) ?: sample?.values ?: Iap2Communications()
            else Iap2Communications()
        val available = buildMap {
            if (mgu) {
                samples.signal?.takeIf { it in 0..4 }?.let { put(0, Iap2Csm.u8(0, it)) }
                samples.registration?.let { put(1, Iap2Csm.u8(1, it)) }
                samples.airplane?.let { put(2, Iap2Csm.u8(2, if (it) 1 else 0)) }
                samples.carrier?.substringBefore('\u0000')?.trim()?.take(64)?.takeIf { it.isNotEmpty() }
                    ?.let { put(4, Iap2Csm.string(4, it)) }
                samples.cellularSupported?.let { put(5, Iap2Csm.u8(5, if (it) 1 else 0)) }
                samples.telephonyEnabled?.let { put(6, Iap2Csm.u8(6, if (it) 1 else 0)) }
                samples.microphoneMuted?.let { put(9, Iap2Csm.u8(9, if (it) 1 else 0)) }
                samples.currentCallCount?.let { put(10, Iap2Csm.u8(10, it)) }
                putAll(mguUnavailableCapabilities)
                samples.callActions.forEach { (id, available) -> put(id, Iap2Csm.u8(id, if (available) 1 else 0)) }
            } else putAll(defaultCommunicationsFields)
        }.filterKeys { it in requested }
        val fields = available.filter { (id, value) ->
            initial || (sample?.simRevision != null && sample.simRevision != lastCommunicationsSimRevision &&
                id in Iap2CommunicationsSampler.simFields) || lastCommunicationsFields[id]?.contentEquals(value) != true
        }
        if (mgu) {
            if (!wifi) {
                lastCommunicationsFields.putAll(available)
                sample?.simRevision?.let { lastCommunicationsSimRevision = it }
            }
            nextCommunicationsSampleAt = nowMillis + if (communications == null) Iap2CommunicationsSampler.CACHE_POLL_MILLIS
                else COMMUNICATIONS_SAMPLE_INTERVAL_MILLIS
        }
        if (!initial && fields.isEmpty()) return null
        val body = fields.values.fold(byteArrayOf()) { bytes, field -> bytes + field }
        if (diagnostics++ < 64) log("IAP2-COMMS: 0x4157 fields=${requested.take(32)} -> " +
            "0x4158 fields=${fields.keys} body_bytes=${body.size}")
        val frame = Iap2Csm.Frame(0x4158, body)
        if (wifi) communicationsReply = CommunicationsReply(frame, sample, fields, initial)
        return frame
    }

    private fun clearCommunicationsSubscription() {
        communicationsReply = null
        communicationsSampler.reset()
        communicationsRequested = null
        lastCommunicationsFields.clear()
        lastCommunicationsSimRevision = null
        nextCommunicationsSampleAt = 0L
    }

    private fun communicationsSamplingFields(requested: Set<Int>) =
        if (detailedCalls) requested else requested - Iap2CommunicationsSource.callFields - 5

    private fun clearCallSubscription() {
        callReplyInFlight = null
        callStatusRequested = false
        requestedCallFields = emptySet()
        sentCalls.clear()
        firstCallSampleDeadline = null
        observeCalls(false)
    }

    private fun rememberCall(report: Iap2CallReport, current: List<Iap2CallReport>) {
        if (report.id != null && current.none { it.id == report.id }) {
            sentCalls.remove(report.id)
            if (sentCalls.isEmpty() && current.singleOrNull()?.state == Iap2CallState.DISCONNECTED) {
                sentCalls[null] = Iap2CallReport(Iap2CallState.DISCONNECTED)
            }
        } else {
            if (report.id != null) sentCalls.remove(null)
            sentCalls[report.id] = report
        }
    }

    private companion object {
        const val POWER_SAMPLE_INTERVAL_MILLIS = 1_000L
        const val COMMUNICATIONS_SAMPLE_INTERVAL_MILLIS = 2_000L
        const val CALL_FIRST_SAMPLE_MILLIS = 2_500L
        val defaultCommunicationsFields = listOf(5, 6, 7, 8, 12, 13, 14, 15, 16, 17)
            .associateWith { Iap2Csm.u8(it, 0) }
        val mguUnavailableCapabilities = listOf(7, 8, 12, 13, 14, 15, 16, 17)
            .associateWith { Iap2Csm.u8(it, 0) }
    }
}
