package io.github.hypercar.iap2

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import java.io.Closeable
import java.io.IOException
import java.util.UUID

/**
 * CatPlay 的手机 EIR 标记。Android 通过系统服务注册更新 EIR，而非 Linux MGMT add_uuid。
 * 原有 Phone 标记可接入 iAP2；宝马档案的额外 UUID 只用于发现。
 * 主 iAP2 监听先注册，本服务失败不影响它；关闭 socket 由系统撤销 SDP/EIR。
 */
internal class CarPlayBluetoothMarker(
    adapter: BluetoothAdapter,
    private val service: Service,
    ownerAlive: () -> Boolean,
    primaryReady: () -> Boolean,
    onRegistrationChanged: () -> Unit,
    onConnection: (BluetoothSocket) -> Unit,
    log: (String) -> Unit,
) : Closeable {
    enum class Service(val serviceName: String, val uuid: UUID, val acceptsIap2: Boolean) {
        PHONE("CarPlay Phone", UUID.fromString("2d8d2466-e14d-451c-88bc-7301abea291a"), true),
        DISCOVERY("CarPlay Discovery", UUID.fromString("02030302-1d19-415f-86f2-22a2106a0a77"), false),
    }

    companion object {
        fun usesDiscoveryMarker(profileId: String): Boolean = profileId.startsWith("bmw_")

        fun forProfile(profileId: String): List<Service> =
            if (usesDiscoveryMarker(profileId)) listOf(Service.DISCOVERY, Service.PHONE) else listOf(Service.PHONE)

        // Order the initial attempts. Each listener keeps its own retry lifecycle afterward.
        fun registrationPrefix(
            services: List<Service>,
            diagnostics: (Service) -> RecoveringListener.Diagnostics?,
        ): List<Service> {
            val pending = services.indexOfFirst { service ->
                val status = diagnostics(service)
                status == null || (status.registrations == 0 && status.registerFailures == 0)
            }
            return if (pending < 0) services else services.take(pending + 1)
        }
    }

    private val lastErrorAt = mutableMapOf<RecoveringListener.FailureStage, Long>()
    @SuppressLint("MissingPermission")
    private val listener = RecoveringListener(
        ownerAlive = ownerAlive,
        open = {
            if (!primaryReady()) throw IOException("等待主 iAP2 服务注册")
            try {
                if (!adapter.isEnabled) throw IOException("蓝牙未开启")
                adapter.listenUsingRfcommWithServiceRecord(service.serviceName, service.uuid)
            } catch (error: RuntimeException) {
                throw IOException("标记服务不可用：${error.javaClass.simpleName}", error)
            }
        },
        accept = { socket: BluetoothServerSocket -> socket.accept() },
        onRegistered = {
            log("BT-MARKER: 系统标记服务已注册 service=${service.name.lowercase()} uuid=${service.uuid} " +
                "scope=local peer_sdp_eir=unverified")
            onRegistrationChanged()
        },
        onFailure = { stage, error ->
            onRegistrationChanged()
            val now = SystemClock.elapsedRealtime()
            val previous = lastErrorAt[stage]
            if (previous == null || now - previous >= 30_000) {
                log("BT-MARKER: service=${service.name.lowercase()} uuid=${service.uuid} " +
                    "failure=${stage.name.lowercase()} error=${error.message}；保留主 iAP2 监听，5s 后重试")
                lastErrorAt[stage] = now
            }
        },
        awaitRetry = { try { Thread.sleep(5_000) } catch (_: InterruptedException) { } },
    )
    private val thread = Thread({
        try {
            while (ownerAlive()) {
                val socket = listener.acceptNext() ?: break
                try {
                    if (service.acceptsIap2) onConnection(socket) else {
                        log("BT-MARKER: 发现标记收到 RFCOMM uuid=${service.uuid}，关闭该探测连接")
                        socket.close()
                    }
                } catch (error: Exception) {
                    runCatching { socket.close() }
                    log("BT-MARKER: 接入失败 ${error.message}")
                }
            }
        } finally { listener.close() }
    }, "carplay-bt-marker").apply { isDaemon = true }

    fun start() = thread.start()
    val isRegistered: Boolean get() = listener.isRegistered
    val registrationDiagnostics: RecoveringListener.Diagnostics get() = listener.diagnostics
    override fun close() {
        listener.close()
        thread.interrupt()
    }
}
