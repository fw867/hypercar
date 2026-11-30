package io.github.hypercar.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Developer-only receive session. Nothing is registered until the user enables the switch. */
internal class DltViewerCapture {
    data class Status(
        val active: Boolean = false,
        val message: String = "已关闭",
        val packets: Long = 0,
        val messages: Long = 0,
        val unsupported: Long = 0,
        val omitted: Long = 0,
        val bytes: Int = 0,
        val markersOnly: Boolean = false,
    )

    private val _status = MutableStateFlow(Status())
    val status = _status.asStateFlow()
    private var capture = ByteArrayOutputStream()
    private var socket: MulticastSocket? = null
    private var worker: Thread? = null
    @Volatile private var stopping = false
    private var acceptingMarkers = false
    private var markerCount = 0
    private var packets = 0L
    private var messages = 0L
    private var unsupported = 0L
    private var omitted = 0L

    @Synchronized
    fun start(context: Context, network: Network?, currentNetwork: () -> Network?) {
        if (worker != null) return
        if (network == null) {
            _status.value = _status.value.copy(message = "等待 HyperCar 识别当前车机 Wi‑Fi")
            return
        }
        capture = ByteArrayOutputStream()
        markerCount = 0
        packets = 0
        messages = 0
        unsupported = 0
        omitted = 0
        stopping = false
        acceptingMarkers = true
        publish(true, "正在加入车机组播")
        worker = Thread({ receive(context.applicationContext, network, currentNetwork) }, "dlt-viewer").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop() {
        val hadMarkers = acceptingMarkers
        acceptingMarkers = false
        if (worker == null) {
            if (hadMarkers) publish(false, _status.value.message)
            return
        }
        stopping = true
        publish(true, "正在停止")
        socket?.close()
    }

    @Synchronized
    fun mark(message: String, epochMs: Long): Boolean {
        if (!acceptingMarkers) return false
        val record = DltStorage.marker(message, epochMs, markerCount)
        if (capture.size() + record.size > CAPACITY) return false
        markerCount++
        capture.write(record)
        publish(worker != null, _status.value.message)
        return true
    }

    @Synchronized
    fun export(): ByteArray = capture.toByteArray()

    private fun receive(context: Context, network: Network, currentNetwork: () -> Network?) {
        var lock: WifiManager.MulticastLock? = null
        var finalStatus = "已停止"
        var joined = false
        try {
            val cm = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
            if (network != currentNetwork() || cm.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) {
                finalStatus = NETWORK_CHANGED
                return
            }
            val interfaceName = cm.getLinkProperties(network)?.interfaceName
                ?: error("车机 Wi‑Fi 接口不可用")
            val networkInterface = NetworkInterface.getByName(interfaceName) ?: error("车机 Wi‑Fi 接口不存在")
            fun interfaceIsCurrent() = network == currentNetwork() &&
                cm.getLinkProperties(network)?.interfaceName == interfaceName

            val group = InetSocketAddress(InetAddress.getByName("239.255.42.99"), 3490)
            MulticastSocket(null).use { opened ->
                synchronized(this) {
                    if (stopping) return
                    socket = opened
                }
                opened.bind(group)
                network.bindSocket(opened)
                if (stopping || !interfaceIsCurrent()) {
                    if (!stopping) finalStatus = NETWORK_CHANGED
                    return
                }
                lock = checkNotNull(context.getSystemService(WifiManager::class.java))
                    .createMulticastLock("hypercar-dlt").apply { setReferenceCounted(false) }
                lock.acquire()
                opened.joinGroup(group, networkInterface)
                joined = true
                opened.soTimeout = ROUTE_CHECK_MS.toInt()
                val listening = "监听中 · $interfaceName · 239.255.42.99:3490"
                synchronized(this) { if (!stopping) publish(true, listening) }
                val buffer = ByteArray(65535)
                val packet = DatagramPacket(buffer, buffer.size)
                var nextUpdate = 0L
                var lastRouteCheck = SystemClock.elapsedRealtime()
                while (!stopping && network == currentNetwork()) {
                    val loopTime = SystemClock.elapsedRealtime()
                    if (loopTime - lastRouteCheck >= ROUTE_CHECK_MS) {
                        if (!interfaceIsCurrent()) break
                        lastRouteCheck = loopTime
                    }
                    packet.length = buffer.size
                    try {
                        opened.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        synchronized(this) {
                            if (!stopping && _status.value.packets != packets) publish(true, listening)
                        }
                        continue
                    }
                    if (stopping || network != currentNetwork()) break
                    val records = DltStorage.records(buffer, packet.length, System.currentTimeMillis())
                    val now = SystemClock.elapsedRealtime()
                    synchronized(this) {
                        if (stopping) return
                        if (network != currentNetwork()) {
                            finalStatus = NETWORK_CHANGED
                            return
                        }
                        packets++
                        if (records == null) unsupported++ else records.forEach { record ->
                            messages++
                            if (capture.size() + record.size <= CAPACITY - MARKER_RESERVE) capture.write(record)
                            else omitted++
                        }
                        // Publish the first packet immediately, then cap UI updates during bursts.
                        if (now >= nextUpdate || packets == 1L) {
                            publish(true, listening)
                            nextUpdate = now + 250
                        }
                    }
                }
                if (!stopping) finalStatus = NETWORK_CHANGED
            }
        } catch (e: Exception) {
            if (!stopping) finalStatus = "监听失败 · ${e.message ?: e.javaClass.simpleName}"
        } finally {
            runCatching { lock?.takeIf { it.isHeld }?.release() }
            synchronized(this) {
                socket = null
                worker = null
                if (!joined) acceptingMarkers = false
                publish(false, finalStatus)
            }
        }
    }

    private fun publish(active: Boolean, message: String) {
        _status.value = Status(active, message, packets, messages, unsupported, omitted, capture.size(),
            markersOnly = !active && acceptingMarkers)
    }

    private companion object {
        const val CAPACITY = 8 * 1024 * 1024
        const val MARKER_RESERVE = 16 * 1024
        const val ROUTE_CHECK_MS = 500L
        const val NETWORK_CHANGED = "车机 Wi‑Fi 已断开或切换"
    }
}
