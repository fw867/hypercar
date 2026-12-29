package io.github.hypercar.iap2

import android.bluetooth.BluetoothClass
import io.github.hypercar.bluetooth.CarTargetPolicy

/** A classic ACL can be brought up by our own RFCOMM connect(). Remember its peer
 * before entering BluetoothSocket.connect so that even a synchronous ACL broadcast
 * belongs to this attempt. Only the client thread consumes the dial budget. */
internal class CcncLink {
    @Volatile var revision = 0L
        private set
    private var peer: String? = null
    private var dialling: String? = null

    @Synchronized fun restart(address: String?): Long {
        peer = address
        dialling = null
        return ++revision
    }

    @Synchronized fun connected(address: String): Boolean {
        if (address.equals(peer, true)) return false
        if (address.equals(dialling, true)) {
            peer = address
            return false
        }
        restart(address)
        return true
    }

    // A disconnect broadcast does not identify an RFCOMM registration. It cannot
    // close a socket or grant another dial by itself. Wait for a new connection.
    @Synchronized fun disconnected(address: String) {
        if (address.equals(peer, true)) peer = null
        if (address.equals(dialling, true)) dialling = null
    }

    @Synchronized fun beginDial(expected: Long, address: String): Boolean {
        if (revision != expected) return false
        dialling = address
        return true
    }

    // A failed dial need not raise an ACL at all. Keep only a confirmed socket
    // or an observed ACL so the first real connection can open a new round.
    @Synchronized fun finishDial(expected: Long, connected: Boolean) {
        if (revision != expected) return
        if (connected && dialling != null) peer = dialling
        dialling = null
    }

    companion object {
        fun allowBondPrompt(start: Long?, current: Long?, paired: Boolean) =
            (start == null || start == current) && (current == null || !paired)

        fun automaticCar(peer: CarTargetPolicy.Peer) = peer.eligible && (peer.knownCar ||
            peer.cachedIap2 || peer.deviceClass == BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO)

        // Autowake can publish the dialled peer as the ACL preference during connect.
        fun preferenceCurrent(before: String?, now: String?, dialling: String?) =
            before.equals(now, true) || dialling != null && dialling.equals(now, true)
    }
}

/** One client thread owns the budget. A new ticket, target, bond or inbound starts a fresh grace period. */
internal class CcncFallback {
    data class Round(val ticket: Long, val selection: RfcommCarSelection, val attempt: Long,
                     val starts: Int, val linkRevision: Long)
    private var round: Round? = null
    private var deadline = 0L
    private var used = false

    fun remaining(key: Round, now: Long): Long {
        if (round != key) {
            round = key
            deadline = now + 8_000
            used = false
        }
        return (deadline - now).coerceAtLeast(0)
    }

    fun available(key: Round) = round == key && !used

    fun claim(key: Round, now: Long, servicePresent: Boolean, current: () -> Boolean): Boolean {
        if (!available(key) || now < deadline || !servicePresent || !current()) return false
        used = true
        return true
    }
}
