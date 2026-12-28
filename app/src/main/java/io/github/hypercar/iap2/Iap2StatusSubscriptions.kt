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
    bluetoothReceiver: String? = null,
    bluetoothProfiles: (Long) -> Iap2BluetoothProfiles? = { null },
    requireConfirmedBluetoothProfiles: Boolean = false,
    private val phoneLists: Iap2PhoneListSubscription = Iap2PhoneListSubscription(),
    communicationsSampler: Iap2CommunicationsSampler? = null,
    private val traceBmwHandoff: Boolean = false,
    private val observePower: () -> Iap2PowerObservation? = Iap2PowerSource::observe,
) {
    private class CallReply(val frame: Iap2Csm.Frame, val sample: Iap2CallSample.Known,
        val report: Iap2CallReport, val previouslySent: Map<String?, Iap2CallReport>, val initial: Boolean)
    private class CommunicationsReply(val frame: Iap2Csm.Frame, val sample: Iap2CommunicationsSampler.Sample?,
        val fields: Map<Int, ByteArray>, val initial: Boolean)

    private var diagnostics = 0
    private var authenticated = false
    private val pending = linkedMapOf<Int, List<Iap2Csm.Frame>>()
    private var callStatusRequested = false
    private var callSubscriptionGeneration = 0L
    private var requestedCallFields = emptySet<Int>()
    private val sentCalls = linkedMapOf<String?, Iap2CallReport>()
    private var callRequestedAt = 0L
    @Volatile private var callReplyInFlight: CallReply? = null
    private var firstCallSampleDeadline: Long? = null
    private val bluetoothUpdates = Iap2BluetoothConnectionUpdates(bluetoothReceiver, bluetoothProfiles, requireConfirmedBluetoothProfiles)
    val bluetoothProfileSamplingGeneration get() = bluetoothUpdates.samplingGeneration
    private var powerFields = emptySet<Int>()
    private var bluetoothPowerSince: Long? = null
    private var powerRequest: Set<Int>? = null
    @Volatile private var powerGeneration = 0L
    private var powerObservation: Iap2PowerObservation? = null
    private var sourcePower = emptyMap<Int, Int>()
    private val reportedSourcePower = mutableMapOf<Int, Int>()
    private var lastPower: Iap2Power? = null
    private var nextPowerSampleAt = 0L
    private var communicationsRequested: Set<Int>? = null
    private var firstCommunicationsSampleDeadline: Long? = null
    val awaitingFirstCommunicationsSample get() = firstCommunicationsSampleDeadline != null
    private val communicationsSampler = communicationsSampler ?: Iap2CommunicationsSampler(
        read = { Iap2CommunicationsSource.snapshot(it, detailedCalls, reportCellularRadio = !mgu) },
    )
    @Volatile private var communicationsReply: CommunicationsReply? = null
    private val lastCommunicationsFields = mutableMapOf<Int, ByteArray>()
    private var lastCommunicationsSimRevision: Long? = null
    private var nextCommunicationsSampleAt = 0L
    val isAuthenticated: Boolean get() = authenticated
    fun authenticated() {
        authenticated = true
        observeCalls(callStatusRequested)
    }
    @Volatile private var acceptsCallState = true

    fun declareCallStateUpdateSupport(receiveIds: Set<Int>?) {
        val allowed = receiveIds == null || Iap2MessageIds.CALL_STATE_UPDATE in receiveIds
        if (allowed == acceptsCallState) return
        acceptsCallState = allowed
        if (!allowed) {
            pending.remove(Iap2MessageIds.START_CALL_STATE_UPDATES)
            clearCallSubscription()
        }
        log("IAP2-CALL: 0x1d01 receive_4155=$allowed wifi=$wifi")
    }

    fun restartLink() {
        acceptsCallState = true
        pending.clear()
        bluetoothUpdates.identify(false, emptyMap())
        clearCallSubscription()
        clearPowerSubscription()
        sourcePower = emptyMap()
        clearCommunicationsSubscription()
        phoneLists.stop()
    }
    @Volatile private var mgu = false
    @Volatile private var suppressLibraryUpdates = wifi && toyotaWildlander && confirmedToyotaRoute
    private var libraryDiagnostics = 0

    fun identify(model: String?, manufacturer: String?) {
        val bmw = manufacturer.equals("BMW Group", ignoreCase = true)
        val isMgu = bmw && (model.equals("MGU", ignoreCase = true) || model?.startsWith("MGU-", ignoreCase = true) == true)
        if (mgu == isMgu) return
        mgu = isMgu
        communicationsRequested?.let { requested ->
            clearCommunicationsSubscription()
            communicationsRequested = requested
            pending[Iap2MessageIds.START_COMMUNICATIONS_UPDATES] = emptyList()
        }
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
        mgu = false
        suppressLibraryUpdates = wifi && toyotaWildlander && confirmedToyotaRoute
        restartLink()
    }

    private fun traceLibrary(message: String) {
        if (wifi && toyotaWildlander && libraryDiagnostics < 24) {
            libraryDiagnostics++
            log("IAP2-LIBRARY: $message")
        }
    }

    fun declareBluetoothUpdateSupport(supported: Boolean, components: Map<Int, String>) {
        bluetoothUpdates.identify(supported, components)
    }

    fun handle(frame: Iap2Csm.Frame): Boolean {
        val bluetoothStart = Iap2MessageIds.START_BLUETOOTH_CONNECTION_UPDATES
        val stop = when (frame.messageId) {
            Iap2MessageIds.STOP_BLUETOOTH_CONNECTION_UPDATES -> {
                if (!wifi) return false
                if (bluetoothUpdates.stop(frame.body)) pending.remove(bluetoothStart)
                return true
            }
            0x4c02 -> if (frame.body.isEmpty()) 0x4c00 else return true
            Iap2MessageIds.STOP_CALL_STATE_UPDATES -> {
                if (frame.body.isNotEmpty()) return true
                clearCallSubscription()
                Iap2MessageIds.START_CALL_STATE_UPDATES
            }
            Iap2MessageIds.STOP_COMMUNICATIONS_UPDATES -> {
                if (frame.body.isNotEmpty()) return true
                clearCommunicationsSubscription()
                Iap2MessageIds.START_COMMUNICATIONS_UPDATES
            }
            0x4172 -> {
                if (frame.body.isNotEmpty()) return true
                phoneLists.stop()
                0x4170
            }
            0xae02 -> {
                if (frame.body.isNotEmpty()) return true
                bluetoothPowerSince?.let { start ->
                    log("BMW-HANDOFF: bluetooth 0xae02 stop_power_updates since_ae00_ms=${clock() - start} link_action=none")
                }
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
                if (!bluetoothUpdates.start(frame.body)) return true
                emptyList()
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
                if (!acceptsCallState) return true
                val fields = Iap2Csm.parseParams(frame.body)
                if (fields.sumOf { it.value.size + Iap2Csm.PARAM_HEADER_BYTES } != frame.body.size ||
                    fields.any { it.value.isNotEmpty() }) return true
                if (wifi) {
                    clearCallSubscription()
                    callRequestedAt = clock()
                } else {
                    callSubscriptionGeneration++
                }
                callStatusRequested = fields.isEmpty() || fields.any { it.id == 2 }
                requestedCallFields = if (detailedCalls) fields.map { it.id }.toSet() else emptySet()
                sentCalls.clear()
                firstCallSampleDeadline = null
                observeCalls(authenticated && callStatusRequested)
                emptyList() // Keep initial-response order and sample the current state at drain time.
            }
            Iap2MessageIds.START_COMMUNICATIONS_UPDATES -> {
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
                if (!phoneLists.start(frame.body)) {
                    if (diagnostics++ < 64) log("IAP2-LIST: malformed 0x4170 ignored")
                    return true
                }
                emptyList()
            }
            0xae00 -> {
                val fields = Iap2Csm.parseParams(frame.body)
                if (fields.sumOf { it.value.size + 4 } != frame.body.size || fields.any { it.value.isNotEmpty() }) return true
                val requested = fields.map { it.id }.toSet()
                if (wifi && requested == powerRequest) return true
                clearPowerSubscription()
                if (!wifi && traceBmwHandoff) bluetoothPowerSince = clock()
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
        val bluetoothStart = Iap2MessageIds.START_BLUETOOTH_CONNECTION_UPDATES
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
            !wifi && !mgu && callStatusRequested && initialCallReply && !awaitingFirstSample ->
                Iap2CallReport(Iap2CallState.DISCONNECTED)
            else -> null
        }
        val callReply = reportedCall?.let {
            val frame = Iap2Csm.Frame(Iap2MessageIds.CALL_STATE_UPDATE, it.wireBody(requestedCallFields))
            if (wifi) callReplyInFlight = CallReply(frame, checkNotNull(known), it, sentCalls.toMap(), initialCallReply)
            else rememberCall(it, currentCalls.orEmpty())
            frame
        }
        val communicationsStart = Iap2MessageIds.START_COMMUNICATIONS_UPDATES
        val initialCommunicationsReply = communicationsStart in pending
        val initialPowerReply = 0xae00 in pending
        val listReply = phoneLists.drain(nowMillis)?.also { reply ->
            if (diagnostics++ < 64) log("IAP2-LIST: 0x4171 fields=${Iap2Csm.parseParams(reply.body).map { it.id }} body_bytes=${reply.body.size}")
        }
        return buildList {
            for ((id, frames) in pending) {
                when (id) {
                    callStart -> callReply?.let(::add)
                    communicationsStart -> communicationsRequested?.let {
                        communicationsUpdate(it, nowMillis, initial = true)?.let(::add)
                    }
                    0x4170 -> listReply?.let(::add)
                    // BMW carplay maps status 0 to unsupported and 1 to explicit user refusal.
                    0xad00 -> add(Iap2Csm.Frame(0xad01, Iap2Csm.u8(0, if (mgu) 0 else 1)))
                    0xae00 -> addAll(powerUpdates(nowMillis, initial = true))
                    0xae03 -> if (!initialPowerReply) addAll(powerReplies(sourcePowerUpdates()))
                    bluetoothStart -> if (bluetoothReady) addAll(bluetoothUpdates.drain())
                    else -> addAll(frames)
                }
            }
            if (!initialCallReply) callReply?.let(::add)
            if (0x4170 !in pending) listReply?.let(::add)
            if (bluetoothReady && bluetoothStart !in pending) addAll(bluetoothUpdates.drain())
            if (!initialPowerReply && (wifi || mgu) && powerFields.isNotEmpty() && nowMillis >= nextPowerSampleAt) {
                addAll(powerUpdates(nowMillis, initial = false))
            }
            val requested = communicationsRequested
            if (!initialCommunicationsReply && requested != null &&
                communicationsSamplingFields(requested).any { it in Iap2CommunicationsSampler.liveFields } &&
                nowMillis >= nextCommunicationsSampleAt) {
                communicationsUpdate(requested, nowMillis, initial = false)?.let(::add)
            }
            val deferredBluetooth = bluetoothStart in pending && !bluetoothReady
            pending.clear()
            if (deferredBluetooth) pending[bluetoothStart] = emptyList()
            if (awaitingFirstCommunicationsSample) pending[communicationsStart] = emptyList()
            if (awaitingFirstSample) pending[callStart] = emptyList() else firstCallSampleDeadline = null
        }
    }

    fun rfcommCallWriteGuard(): () -> Boolean {
        val generation = callSubscriptionGeneration
        return { callSubscriptionGeneration == generation }
    }

    fun powerWriteGuard(): () -> Boolean {
        val generation = powerGeneration
        return { powerGeneration == generation }
    }

    fun guardPhoneListReply(frame: Iap2Csm.Frame): Iap2QueuedControl? =
        if (frame.messageId == 0x4171) phoneLists.guard(frame) else null

    fun guardCommunicationsReply(frame: Iap2Csm.Frame): Iap2QueuedControl? {
        if (frame.messageId != Iap2MessageIds.COMMUNICATIONS_UPDATE) return null
        val reply = checkNotNull(communicationsReply?.takeIf { it.frame === frame })
        val current = {
            communicationsReply === reply && (reply.sample == null || communicationsSampler.isCurrent(reply.sample))
        }
        return Iap2QueuedControl(frame, canStart = current, liveSourceAllowsFirstWrite = current,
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
                    if (reply.initial) pending[Iap2MessageIds.START_COMMUNICATIONS_UPDATES] = emptyList()
                }
            })
    }

    fun guardWifiReply(frame: Iap2Csm.Frame): Iap2QueuedControl? = when (frame.messageId) {
        0x4c04 -> if (wifi && toyotaWildlander) {
            val allowed = { !suppressLibraryUpdates }
            Iap2QueuedControl(frame, canStart = allowed, liveSourceAllowsFirstWrite = allowed)
        } else null
        Iap2MessageIds.COMMUNICATIONS_UPDATE -> guardCommunicationsReply(frame)
        Iap2MessageIds.CALL_STATE_UPDATE -> {
            val reply = checkNotNull(callReplyInFlight?.takeIf { it.frame === frame })
            val current = {
                val reports = (callState() as? Iap2CallSample.Known)?.reports()
                acceptsCallState && callReplyInFlight === reply && clock() < reply.sample.writeDeadline &&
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
            val current = powerWriteGuard()
            Iap2QueuedControl(frame, canStart = current, liveSourceAllowsFirstWrite = current)
        }
        Iap2MessageIds.BLUETOOTH_CONNECTION_UPDATE -> bluetoothUpdates.guard(frame)
        0x4171 -> guardPhoneListReply(frame)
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
        // Generic Wi-Fi peers can repeat Start indefinitely. Keep one observation per
        // subscription and check its latest value without polling Binder on each tick.
        if (initial && wifi && !mgu && powerFields.isNotEmpty()) powerObservation = observePower()
        val snapshot = if (powerFields.isEmpty()) Iap2Power() else powerObservation?.read?.invoke() ?: power()
        val previous = lastPower
        val values = (if (initial) sourcePowerUpdates() else emptyList()) + snapshot.fields(powerFields, previous)
        lastPower = Iap2Power(
            snapshot.externalCharger ?: previous?.externalCharger,
            snapshot.chargingState ?: previous?.chargingState,
            snapshot.level ?: previous?.level,
        )
        nextPowerSampleAt = nowMillis + if (mgu) MGU_POWER_INTERVAL_MILLIS else WIFI_POWER_INTERVAL_MILLIS
        val emptyInitialReply = initial && (!wifi || powerRequest.orEmpty().none { it in 0..1 } ||
            powerFields.isNotEmpty())
        return powerReplies(values, emptyInitialReply)
    }

    private fun powerReplies(values: List<ByteArray>, emptyReply: Boolean = false): List<Iap2Csm.Frame> {
        if (values.isEmpty() && emptyReply) return listOf(Iap2Csm.Frame(0xae01, byteArrayOf()))
        return values.map { Iap2Csm.Frame(0xae01, it) }
    }

    private fun clearPowerSubscription() {
        bluetoothPowerSince = null
        powerGeneration++
        powerObservation?.close?.invoke()
        powerObservation = null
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
        if (communicationsReply != null) return null
        val samplingFields = communicationsSamplingFields(requested)
        val sample = if (communications == null) {
            communicationsSampler.snapshotForReply(samplingFields)
        } else null
        if (!mgu && initial && communications == null && sample == null &&
            samplingFields.any { it in Iap2CommunicationsSampler.liveFields }) {
            val deadline = firstCommunicationsSampleDeadline ?: (nowMillis + COMMUNICATIONS_FIRST_SAMPLE_MILLIS)
            if (nowMillis < deadline) {
                firstCommunicationsSampleDeadline = deadline
                return null
            }
        }
        firstCommunicationsSampleDeadline = null
        val samples = communications?.invoke(requested) ?: sample?.values ?: Iap2Communications()
        val available = buildMap {
            val reportNetwork = mgu || samples.cellularSupported == true
            if (reportNetwork) {
                val signal = if (!mgu && samples.airplane == true) 0 else samples.signal
                signal?.takeIf { it in 0..4 }?.let { put(0, Iap2Csm.u8(0, it)) }
                samples.registration?.let { put(1, Iap2Csm.u8(1, it)) }
            }
            samples.airplane?.let { put(2, Iap2Csm.u8(2, if (it) 1 else 0)) }
            if (reportNetwork) {
                samples.carrier?.substringBefore('\u0000')?.trim()?.take(64)?.takeIf { it.isNotEmpty() }
                    ?.let { put(4, Iap2Csm.string(4, it)) }
            }
            samples.cellularSupported?.let { put(5, Iap2Csm.u8(5, if (it) 1 else 0)) }
            samples.telephonyEnabled?.let { put(6, Iap2Csm.u8(6, if (it) 1 else 0)) }
            samples.microphoneMuted?.let { put(9, Iap2Csm.u8(9, if (it) 1 else 0)) }
            samples.currentCallCount?.let { put(10, Iap2Csm.u8(10, it)) }
            putAll(unavailableCommunicationsCapabilities)
            samples.callActions.forEach { (id, available) -> put(id, Iap2Csm.u8(id, if (available) 1 else 0)) }
        }.filterKeys { it in requested }
        val fields = available.filter { (id, value) ->
            initial || (mgu && sample?.simRevision != null && sample.simRevision != lastCommunicationsSimRevision &&
                id in Iap2CommunicationsSampler.simFields) || lastCommunicationsFields[id]?.contentEquals(value) != true
        }
        nextCommunicationsSampleAt = nowMillis + if (communications == null) Iap2CommunicationsSampler.CACHE_POLL_MILLIS
            else COMMUNICATIONS_SAMPLE_INTERVAL_MILLIS
        if (!initial && fields.isEmpty()) return null
        val body = fields.values.fold(byteArrayOf()) { bytes, field -> bytes + field }
        if (diagnostics++ < 64) log("IAP2-COMMS: 0x4157 fields=${requested.take(32)} -> " +
            "0x4158 fields=${fields.keys} body_bytes=${body.size}")
        val frame = Iap2Csm.Frame(Iap2MessageIds.COMMUNICATIONS_UPDATE, body)
        communicationsReply = CommunicationsReply(frame, sample, fields, initial)
        return frame
    }

    private fun clearCommunicationsSubscription() {
        communicationsReply = null
        firstCommunicationsSampleDeadline = null
        communicationsSampler.reset()
        communicationsRequested = null
        lastCommunicationsFields.clear()
        lastCommunicationsSimRevision = null
        nextCommunicationsSampleAt = 0L
    }

    private fun communicationsSamplingFields(requested: Set<Int>): Set<Int> {
        val fields = if (detailedCalls) requested else requested - Iap2CommunicationsSource.callFields
        if (mgu) return if (detailedCalls) fields else fields - 5
        // Network fields require a cellular radio, and the signal is zero in airplane mode.
        return buildSet {
            addAll(fields)
            if (0 in fields || 1 in fields || 4 in fields) add(5)
            if (0 in fields) add(2)
        }
    }

    private fun clearCallSubscription() {
        callSubscriptionGeneration++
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
        const val MGU_POWER_INTERVAL_MILLIS = 1_000L
        const val WIFI_POWER_INTERVAL_MILLIS = 5_000L
        const val COMMUNICATIONS_SAMPLE_INTERVAL_MILLIS = 2_000L
        const val COMMUNICATIONS_FIRST_SAMPLE_MILLIS = 400L
        const val CALL_FIRST_SAMPLE_MILLIS = 2_500L
        val unavailableCommunicationsCapabilities = listOf(7, 8, 12, 13, 14, 15, 16, 17)
            .associateWith { Iap2Csm.u8(it, 0) }
    }
}
