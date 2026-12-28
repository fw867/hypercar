package io.github.hypercar.iap2

import io.github.hypercar.core.RustCoreBridge
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import kotlin.math.roundToLong

/** A vehicle GNSS fix for in-process consumers. Received time uses the Wi-Fi worker's monotonic clock. */
data class Iap2VehicleLocation(
    val latitudeDegrees: Double,
    val longitudeDegrees: Double,
    val receivedAtMillis: Long,
    val altitudeMeters: Double? = null,
    val speedMetersPerSecond: Double? = null,
    val bearingDegrees: Double? = null,
    val utc: LocalDateTime? = null,
    val fixQuality: Int = 1,
    val satellitesUsed: Int = 0,
    val hdop: Double? = null,
    internal val subscription: Any? = null,
) {
    override fun toString(): String = "Iap2VehicleLocation(receivedAtMillis=$receivedAtMillis)"
}

internal const val LOCATION_WHEEL_SPEED_SELECTOR = 4
internal const val WHEEL_SPEED_LIFETIME_MILLIS = 5_000L

/** Independent of GNSS and stamped on the Wi-Fi worker's monotonic clock. */
data class Iap2WheelSpeed(
    val metersPerSecond: Double,
    val receivedAtMillis: Long,
    val gear: Char,
    /** Vehicle clock, only comparable between samples on this link. */
    val sampleTimeMillis: Long,
    internal val subscription: Any? = null,
)

/** Owned by one authenticated Wi-Fi control link. Raw NMEA never leaves this class. */
internal class Iap2VehicleLocationSession(
    private val onLocation: (Iap2VehicleLocation?) -> Unit,
    private val onWheelSpeed: (Iap2WheelSpeed?) -> Unit,
    private val ccncWheel: Boolean = false,
) {
    data class SubscriptionChange(val stopPrevious: Boolean, val start: Iap2QueuedControl?)

    private var requested = emptySet<Int>()
    // StateFlow may conflate a reset to null and the first sample of a new subscription.
    private var subscriptionGeneration = Any()
    private var startWrittenAt: Long? = null
    private var pendingStartSequence: Int? = null
    private var fix: Iap2VehicleLocation? = null
    private var fixTime: String? = null
    val hasFix: Boolean get() = fix != null
    var wheelSpeed: Iap2WheelSpeed? = null
        private set

    val awaitingStartWrite get() = requested.isNotEmpty() && startWrittenAt == null

    fun subscribe(peer: Iap2Messages.Identification): SubscriptionChange? {
        val next = peer.locationNmeaTypes
        if (next == requested) return null
        val stopPrevious = requested.isNotEmpty()
        reset()
        requested = next
        val generation = subscriptionGeneration
        val start = next.takeIf { it.isNotEmpty() }?.let {
            val body = it.sorted().fold(byteArrayOf()) { body, id -> body + Iap2Csm.param(id, byteArrayOf()) }
            Iap2QueuedControl(Iap2Csm.Frame(Iap2MessageIds.START_LOCATION_INFORMATION, body),
                canStart = { generation === subscriptionGeneration },
                onFinalSequenceAssigned = { if (generation === subscriptionGeneration) pendingStartSequence = it },
                onWrittenAt = { if (generation === subscriptionGeneration) startWrittenAt = it })
        }
        return SubscriptionChange(stopPrevious, start)
    }

    fun onPeerAcknowledgement(ack: Int, lastSent: Int) {
        val start = pendingStartSequence ?: return
        val sentDistance = (lastSent - start) and 255
        if (sentDistance < 128 && ((ack - start) and 255) <= sentDistance) pendingStartSequence = null
    }

    fun receive(body: ByteArray, startedAt: Long, arrivedAt: Long, now: Long) {
        val writtenAt = startWrittenAt ?: return
        if (pendingStartSequence != null || startedAt < writtenAt || body.size !in 1..MAX_BODY_BYTES) return
        val params = Iap2Csm.parseParams(body)
        if (params.sumOf { it.value.size + Iap2Csm.PARAM_HEADER_BYTES } != body.size) return
        // xiap2 0x60e0c..0x60e98 iterates over repeated parameter-0 C strings.
        for ((id, value) in params) {
            if (id != 0 || value.size !in 2..MAX_PARAM_BYTES || value.last() != 0.toByte()) continue
            if (value.dropLast(1).any { it.toInt() !in 32..126 && it.toInt() != 13 && it.toInt() != 10 }) continue
            val nmea = value.decodeToString(endIndex = value.size - 1)
            for (sentence in nmea.lineSequence()) receiveSentence(sentence, arrivedAt, now - arrivedAt)
        }
    }

    fun expire(now: Long) {
        fix?.let { if (now - it.receivedAtMillis >= FIX_LIFETIME_MILLIS) clearFix() }
        // wheelSpeed 持久保留，不做 5s 过期清空（hyundai_ccnc 挡位/车速需常驻）。
    }

    fun reset() {
        subscriptionGeneration = Any()
        requested = emptySet()
        startWrittenAt = null
        pendingStartSequence = null
        clearFix()
        clearWheelSpeed()
    }

    private fun receiveSentence(sentence: String, arrivedAt: Long, age: Long) {
        val wheelSentence = sentence.startsWith("\$PASCD,")
        if (wheelSentence) {
            if (LOCATION_WHEEL_SPEED_SELECTOR !in requested || age >= WHEEL_SPEED_LIFETIME_MILLIS) return
        } else if (age >= FIX_LIFETIME_MILLIS) return
        val limit = if (wheelSentence) MAX_PARAM_BYTES - 1 else MAX_SENTENCE_LENGTH
        if (sentence.length !in 9..limit || sentence[0] != '$') return
        val star = sentence.lastIndexOf('*')
        if (star != sentence.length - 3) return
        val high = sentence[star + 1].digitToIntOrNull(16) ?: return
        val low = sentence[star + 2].digitToIntOrNull(16) ?: return
        val checksum = (high shl 4) or low
        val payload = sentence.substring(1, star)
        if (payload.fold(0) { total, char -> total xor char.code } != checksum) return
        val fields = payload.split(',')
        if (wheelSentence) {
            receiveWheelSpeed(fields, arrivedAt)
            return
        }
        val header = fields[0]
        if (header.length != 5 || header.take(2) !in GPS_TALKERS) return
        val kind = when (header.substring(2)) { "GGA" -> 1; "RMC" -> 2; else -> return }
        if (kind !in requested || fields.size < 10) return
        val gga = kind == 1
        val utc = fields[1].takeIf(UTC_TIME::matches) ?: return
        val quality = if (gga) fields[6].toIntOrNull() ?: return else null
        if (!gga && fields[2] !in setOf("A", "V")) return
        if (quality == 0 || !gga && (fields[2] == "V" || fields.getOrNull(12) in setOf("N", "S", "M"))) {
            clearFix()
            return
        }
        if (quality != null && quality !in 1..6) return
        val start = if (gga) 2 else 3
        val lat = coordinate(fields[start], fields[start + 1], 2, "N", "S", 90) ?: return
        val lon = coordinate(fields[start + 2], fields[start + 3], 3, "E", "W", 180) ?: return
        // Omitted fractional seconds and trailing fractional zeros denote the same instant.
        val timeKey = if ('.' in utc) utc.trimEnd('0').trimEnd('.') else utc
        val previous = fix.takeIf { fixTime == timeKey }
        val altitude = if (gga && fields.getOrNull(10) == "M") finiteNumber(fields[9]) else previous?.altitudeMeters
        val speed = if (gga) previous?.speedMetersPerSecond else finiteNumber(fields[7])
            ?.takeIf { it >= 0 }?.times(1852.0 / 3600.0)
        val course = if (gga) previous?.bearingDegrees else finiteNumber(fields[8])?.takeIf { it >= 0 && it < 360 }
        fixTime = timeKey
        val dateTime = if (gga) previous?.utc else nmeaUtc(fields[9], utc)
        val satellitesUsed = if (gga) fields[7].toIntOrNull()?.takeIf { it in 0..128 } ?: 0
            else previous?.satellitesUsed ?: 0
        val hdop = if (gga) finiteNumber(fields[8])?.takeIf { it in 0.0..100.0 } else previous?.hdop
        val next = Iap2VehicleLocation(lat, lon, arrivedAt, altitude, speed, course,
            dateTime, quality ?: previous?.fixQuality ?: 1, satellitesUsed, hdop, subscriptionGeneration)
        fix = next
        onLocation(next)
    }

    private fun receiveWheelSpeed(fields: List<String>, now: Long) {
        // Verified $PASCD variant: monotonic seconds, C, gear, 0, count, then offset and m/s pairs.
        val count = fields.getOrNull(5)?.toIntOrNull()?.takeIf { it in 1..MAX_WHEEL_SAMPLES } ?: return
        if (fields.size != 6 + count * 2 || fields[2] != "C" || fields[4] != "0" ||
            fields[3].singleOrNull()?.let { it in "PRND" } != true) return
        val base = finiteNumber(fields[1])?.takeIf { it >= 0 } ?: return
        var lastOffset = 0.0
        var lastSpeed = 0.0
        for (index in 0 until count) {
            val offset = finiteNumber(fields[6 + index * 2])?.takeIf { it >= lastOffset } ?: return
            val speed = finiteNumber(fields[7 + index * 2])?.takeIf { it >= 0 } ?: return
            lastOffset = offset
            lastSpeed = speed
        }
        // PASCD batches use one gear and offsets in seconds. Only publish the newest point.
        val sampleMillis = (base + lastOffset) * 1000
        if (sampleMillis >= Long.MAX_VALUE.toDouble()) return
        val sampleTime = sampleMillis.roundToLong()
        // A stale sentence must not overwrite a newer stop in StateFlow before it is collected.
        val latest = wheelSpeed
        if (latest != null && sampleTime <= latest.sampleTimeMillis) return
        val sample = Iap2WheelSpeed(lastSpeed, now, fields[3].single(), sampleTime, subscriptionGeneration)
        wheelSpeed = sample
        onWheelSpeed(sample)
        if (ccncWheel) {
            RustCoreBridge.nativeUpdateWheelSpeed(
                sample.gear.code, (sample.metersPerSecond * 10).roundToLong(), sample.receivedAtMillis)
        }
    }

    private fun clearFix() {
        fixTime = null
        if (fix == null) return
        fix = null
        onLocation(null)
    }

    private fun clearWheelSpeed() {
        if (wheelSpeed == null) return
        wheelSpeed = null
        onWheelSpeed(null)
    }

    private fun coordinate(value: String, direction: String, digits: Int, positive: String, negative: String, max: Int): Double? {
        val whole = value.substringBefore('.')
        val decimals = value.substringAfter('.', "")
        if (whole.length != digits + 2 || !whole.all { it in '0'..'9' } || !decimals.all { it in '0'..'9' }) return null
        val degrees = whole.take(digits).toInt()
        val minutes = value.drop(digits).toDoubleOrNull() ?: return null
        if (minutes >= 60 || degrees > max || degrees == max && minutes > 0) return null
        val coordinate = degrees + minutes / 60
        return when (direction) { positive -> coordinate; negative -> -coordinate; else -> null }
    }

    private fun finiteNumber(value: String): Double? = value.takeIf(DECIMAL::matches)?.toDoubleOrNull()?.takeIf(Double::isFinite)

    private fun nmeaUtc(date: String, time: String): LocalDateTime? {
        if (date.length != 6 || !date.all { it in '0'..'9' }) return null
        return try {
            LocalDateTime.parse(date + time.take(6), UTC_DATE_TIME)
        } catch (_: DateTimeParseException) {
            null
        }
    }

    private companion object {
        val UTC_TIME = Regex("(?:[01][0-9]|2[0-3])[0-5][0-9](?:[0-5][0-9]|60)(?:\\.[0-9]+)?")
        val UTC_DATE_TIME = DateTimeFormatter.ofPattern("ddMMuuHHmmss").withResolverStyle(ResolverStyle.STRICT)
        val DECIMAL = Regex("-?[0-9]+(?:\\.[0-9]+)?")
        val GPS_TALKERS = setOf("GP", "GN", "GA", "GB", "BD", "GL", "GQ")
        const val MAX_BODY_BYTES = 4096
        const val MAX_PARAM_BYTES = 1024
        const val MAX_SENTENCE_LENGTH = 160
        const val MAX_WHEEL_SAMPLES = 32
        const val FIX_LIFETIME_MILLIS = 10_000
    }
}
