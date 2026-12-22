package io.github.hypercar.yadea

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import io.github.hypercar.session.AsyncLogcat as Log
import io.github.hypercar.bluetooth.BtProfiles
import io.github.hypercar.settings.SettingsStore
import java.io.Closeable
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A scanned instrument AP. [bssid] and [password] are derived from the scan result. */
internal data class YadeaApCandidate(val ssid: String, val bssid: String, val password: String, val rssi: Int)

/** Wi-Fi credentials derived from a paired Bluetooth device's MAC. */
internal data class YadeaApProfile(val ssid: String, val password: String, val wifiMac: String)

internal data class YadeaBleDevice(val name: String, val address: String, val label: String = name)

internal fun matchesYadeaName(name: String): Boolean =
    name.length >= 5 && name.startsWith("YD", ignoreCase = true) && name.endsWith("ICM", ignoreCase = true)

internal fun YadeaBleDevice.matchesInstrumentName(name: String): Boolean =
    this.name != address && name.equals("${this.name}ICM", ignoreCase = true)

internal object YadeaAp {
    const val TARGET_IP = "192.168.7.1"

    private val MAC = Regex("(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
    private const val PRIVACY_BSSID = "02:00:00:00:00:00"

    /**
     * toupinNew scan-mode password: "Yadea@" + MAC assembled from "C1" + BSSID bytes 2..5
     * + the two hex chars immediately before "ICM". Falls back to the raw BSSID when the SSID
     * suffix or BSSID cannot satisfy that layout.
     */
    fun passwordFromAp(ssid: String, bssid: String): String {
        val last2 = ssid.dropLast(3).takeLast(2).uppercase(Locale.US)
        val parts = bssid.split(":")
        val mac = if (last2.length == 2 && last2.all { it.digitToIntOrNull(16) != null } && parts.size == 6) {
            (listOf("C1") + parts.subList(1, 5) + last2).joinToString(":")
        } else {
            bssid
        }
        return "Yadea@$mac"
    }

    /**
     * toupinNew BLE-derived profile: SSID = "YD" + last four BLE MAC bytes + "ICM";
     * password = "Yadea@" + Wi-Fi MAC with the second byte incremented by 0x82.
     */
    fun profileFromBleMac(bleMac: String): YadeaApProfile? {
        val parts = bleMac.trim().split(":")
        if (parts.size != 6) return null
        return try {
            val bytes = parts.map { it.trim().toInt(16) and 0xFF }
            val wifiMac = bytes.toMutableList().apply { this[1] = (this[1] + 0x82) and 0xFF }
                .joinToString(":") { String.format(Locale.US, "%02X", it) }
            val ssid = "YD" + bytes.drop(2).joinToString("") { String.format(Locale.US, "%02X", it) } + "ICM"
            YadeaApProfile(ssid, "Yadea@$wifiMac", wifiMac)
        } catch (_: NumberFormatException) {
            null
        }
    }

    fun scanPermissions(): Array<String> =
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

    fun hasScanPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun isLocationEnabled(context: Context): Boolean =
        context.getSystemService(LocationManager::class.java)?.isLocationEnabled == true

    fun scanBlockReason(context: Context): String? = when {
        !hasScanPermission(context) -> "请授予精确位置权限，再扫描仪表 AP。"
        !isLocationEnabled(context) -> "请打开系统定位服务，再扫描仪表 AP。"
        else -> null
    }

    @SuppressLint("MissingPermission")
    fun bondedDevices(context: Context): List<YadeaBleDevice> {
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) return emptyList()
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return emptyList()
        val bonded = try {
            adapter.bondedDevices ?: return emptyList()
        } catch (_: SecurityException) {
            return emptyList()
        }
        return bonded.mapNotNull { device ->
            val address = runCatching { device.address }.getOrNull()?.trim().orEmpty().uppercase(Locale.US)
                .takeIf(::validMac) ?: return@mapNotNull null
            val name = runCatching { device.name }.getOrNull()?.trim().orEmpty().ifBlank { address }
            val label = runCatching { device.alias }.getOrNull()?.trim().orEmpty().ifBlank { name }
            YadeaBleDevice(name, address, label)
        }.distinctBy { it.address }.sortedBy { it.label.lowercase(Locale.US) }
    }

    suspend fun connectedBondedDevices(context: Context): List<YadeaBleDevice> =
        withContext(Dispatchers.IO) {
            bondedDevices(context).filter { device ->
                BtProfiles.connectedNames(context, device.address).isNotEmpty()
            }
        }

    private fun validMac(address: String): Boolean =
        MAC.matches(address) && !address.equals("02:00:00:00:00:00", ignoreCase = true) &&
            address != "00:00:00:00:00:00" && !address.equals("FF:FF:FF:FF:FF:FF", ignoreCase = true)

    private fun normalizedSsid(result: ScanResult): String? {
        val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            result.wifiSsid?.toString()
        } else {
            @Suppress("DEPRECATION")
            result.SSID
        }
        return raw?.trim()?.trim('"')?.takeIf { it.isNotEmpty() }
    }

    internal fun candidatesFrom(results: List<ScanResult>): List<YadeaApCandidate> =
        results.mapNotNull { result ->
            val ssid = normalizedSsid(result) ?: return@mapNotNull null
            if (SettingsStore.yadea.filterInstrumentNames && !matchesYadeaName(ssid)) {
                return@mapNotNull null
            }
            val bssid = result.BSSID?.uppercase(Locale.US)
                ?.takeUnless { it.isBlank() || it == PRIVACY_BSSID } ?: return@mapNotNull null
            YadeaApCandidate(ssid, bssid, passwordFromAp(ssid, bssid), result.level)
        }.distinctBy { it.bssid }.sortedByDescending { it.rssi }
}

/** Reads nearby APs while the scan dialog is open. */
@SuppressLint("MissingPermission")
internal class YadeaApScanner(context: Context) {
    private val app = context.applicationContext

    suspend fun discover(onCandidates: (List<YadeaApCandidate>) -> Unit): Unit =
        withContext(Dispatchers.Main.immediate) {
            ensureScanPermission()
            val wifi = app.getSystemService(WifiManager::class.java)
                ?: throw IOException("无法打开系统 Wi-Fi 服务")
            val results = Channel<Boolean>(Channel.CONFLATED)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) {
                        results.trySend(intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false))
                    }
                }
            }
            val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                app.registerReceiver(receiver, filter)
            }
            try {
                val requested = wifi.startScan()
                var previous: List<YadeaApCandidate>? = null
                var freshResults = false
                withTimeoutOrNull(SCAN_WINDOW_MS) {
                    while (true) {
                        ensureScanPermission()
                        val current = YadeaAp.candidatesFrom(wifi.scanResults)
                        if (current != previous) {
                            previous = current
                            onCandidates(current)
                        }
                        if (withTimeoutOrNull(REFRESH_MS) { results.receive() } == true) freshResults = true
                    }
                }
                if (!freshResults && previous.isNullOrEmpty()) {
                    throw IOException(
                        if (requested) "系统未返回新的 Wi-Fi 扫描结果，请重试。"
                        else "系统暂未启动 Wi-Fi 扫描，请稍后重试。",
                    )
                }
            } catch (error: SecurityException) {
                throw IOException(YadeaAp.scanBlockReason(app) ?: "系统拒绝读取 Wi-Fi 扫描结果，请检查定位权限。", error)
            } finally {
                runCatching { app.unregisterReceiver(receiver) }
            }
        }

    private fun ensureScanPermission() {
        YadeaAp.scanBlockReason(app)?.let { throw IOException(it) }
    }

    private companion object {
        const val SCAN_WINDOW_MS = 14_000L
        const val REFRESH_MS = 1_000L
    }
}

/**
 * Owns a local-only [WifiNetworkSpecifier] request for the duration of one projection session.
 * The returned [Network] is handed to [YadeaTransport] so sockets are bound per-network.
 */
internal class YadeaApNetwork(context: Context) : Closeable {
    private val connectivityManager =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val lock = Any()
    private var activeCallback: ApCallback? = null
    private var closed = false

    suspend fun connect(ssid: String, password: String, bssid: String? = null): Network {
        currentCoroutineContext().ensureActive()
        require(ssid.isNotBlank() && password.isNotBlank()) { "仪表 AP 名称或密码为空" }
        val specifier = WifiNetworkSpecifier.Builder().apply {
            setSsid(ssid)
            setWpa2Passphrase(password)
            bssid?.let { setBssid(MacAddress.fromString(it)) }
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        val callback = ApCallback()
        try {
            synchronized(lock) {
                if (closed) throw CancellationException("仪表 AP 连接已关闭")
                check(activeCallback == null) { "仪表 AP 请求已存在" }
                activeCallback = callback
                try {
                    connectivityManager.requestNetwork(request, callback, REQUEST_TIMEOUT_MS)
                } catch (error: RuntimeException) {
                    release(callback)
                    throw IOException("连接仪表 AP 失败：${error.localizedMessage ?: error.javaClass.simpleName}", error)
                }
            }
            val network = callback.result.await()
            currentCoroutineContext().ensureActive()
            return network
        } catch (cancelled: CancellationException) {
            synchronized(lock) { release(callback) }
            throw cancelled
        }
    }

    private inner class ApCallback : ConnectivityManager.NetworkCallback() {
        val result = CompletableDeferred<Network>()
        private var connectedNetwork: Network? = null

        override fun onAvailable(network: Network) {
            synchronized(lock) {
                if (activeCallback !== this || connectedNetwork != null) return
                connectedNetwork = network
                result.complete(network)
            }
        }

        override fun onUnavailable() {
            synchronized(lock) {
                release(this, IOException("系统未能连接仪表 AP，请确认 AP 已开启并重试"))
            }
        }

        override fun onLost(network: Network) {
            synchronized(lock) {
                if (connectedNetwork == network) release(this)
            }
        }
    }

    // Call with lock held so request registration and teardown cannot cross.
    private fun release(callback: ApCallback, failure: IOException? = null) {
        if (activeCallback !== callback) return
        activeCallback = null
        try {
            connectivityManager.unregisterNetworkCallback(callback)
        } catch (_: IllegalArgumentException) {
            // Android already released the callback after onUnavailable or failed registration.
        } catch (error: RuntimeException) {
            Log.w("YadeaApNetwork", "Could not unregister the AP network request", error)
        } finally {
            if (failure == null) callback.result.cancel()
            else callback.result.completeExceptionally(failure)
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            activeCallback?.let { release(it) }
        }
    }

    private companion object {
        const val REQUEST_TIMEOUT_MS = 30_000
    }
}
