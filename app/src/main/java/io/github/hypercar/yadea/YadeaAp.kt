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
import io.github.hypercar.settings.SettingsStore
import java.io.Closeable
import java.io.IOException
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A scanned instrument AP. [bssid] and [password] are derived from the scan result. */
internal data class YadeaApCandidate(val ssid: String, val bssid: String, val password: String, val rssi: Int)

/** Wi-Fi credentials derived from a paired Bluetooth device's MAC. */
internal data class YadeaApProfile(val ssid: String, val password: String, val wifiMac: String)

internal data class YadeaBleDevice(val name: String, val address: String)

internal fun matchesYadeaName(name: String): Boolean =
    name.length >= 5 && name.startsWith("YD", ignoreCase = true) && name.endsWith("ICM", ignoreCase = true)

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

    fun permissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        add(Manifest.permission.BLUETOOTH_CONNECT)
    }.toTypedArray()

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
            YadeaBleDevice(name, address)
        }.distinctBy { it.address }.sortedBy { it.name.lowercase(Locale.US) }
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

/** Transient Wi-Fi AP scan for YD…ICM hotspots. */
@SuppressLint("MissingPermission")
internal class YadeaApScanner(context: Context) : Closeable {
    private val app = context.applicationContext
    private val wifi = app.getSystemService(WifiManager::class.java)
        ?: throw IOException("无法打开系统 Wi-Fi 服务")
    private val results = Channel<Unit>(Channel.CONFLATED)
    private var closed = false
    private var receiverRegistered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) results.trySend(Unit)
        }
    }

    suspend fun discover(onCandidates: (List<YadeaApCandidate>) -> Unit) =
        withContext(Dispatchers.Main.immediate) {
            check(!closed) { "AP 扫描已关闭" }
            ensureScanPermission()
            val filter = IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                app.registerReceiver(receiver, filter)
            }
            receiverRegistered = true
            try {
                if (!wifi.startScan()) publishCurrent(onCandidates, null)
                var previous: List<YadeaApCandidate>? = null
                withTimeoutOrNull(SCAN_WINDOW_MS) {
                    while (true) {
                        ensureScanPermission()
                        previous = publishCurrent(onCandidates, previous)
                        withTimeoutOrNull(REFRESH_MS) { results.receive() }
                    }
                }
            } finally {
                runCatching { app.unregisterReceiver(receiver) }
                receiverRegistered = false
            }
            Unit
        }

    private fun publishCurrent(
        onCandidates: (List<YadeaApCandidate>) -> Unit,
        previous: List<YadeaApCandidate>?,
    ): List<YadeaApCandidate> {
        val current = YadeaAp.candidatesFrom(
            runCatching { wifi.scanResults }.getOrNull().orEmpty(),
        )
        if (current != previous) onCandidates(current)
        return current
    }

    private fun ensureScanPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (app.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) !=
                PackageManager.PERMISSION_GRANTED
            ) throw IOException("请先授予附近 Wi-Fi 设备权限，再扫描仪表 AP")
        } else {
            if (app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
                PackageManager.PERMISSION_GRANTED
            ) throw IOException("请先授予精确位置权限，再扫描仪表 AP")
            if (app.getSystemService(LocationManager::class.java)?.isLocationEnabled == false) {
                throw IOException("请先打开手机定位服务，再扫描仪表 AP")
            }
        }
    }

    override fun close() {
        closed = true
        if (receiverRegistered) runCatching { app.unregisterReceiver(receiver) }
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
    private var activeCallback: ConnectivityManager.NetworkCallback? = null
    private var activeNetwork: Network? = null

    suspend fun connect(ssid: String, password: String, bssid: String? = null): Network {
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
        return suspendCancellableCoroutine { continuation ->
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    synchronized(lock) {
                        activeNetwork = network
                        activeCallback = this
                    }
                    if (continuation.isActive) continuation.resume(network)
                }

                override fun onUnavailable() {
                    synchronized(lock) {
                        if (activeCallback === this) activeCallback = null
                    }
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            IOException("系统未能连接仪表 AP，请确认 AP 已开启并重试"),
                        )
                    }
                }

                override fun onLost(network: Network) {
                    synchronized(lock) {
                        if (activeNetwork == network) activeNetwork = null
                        if (activeCallback === this) activeCallback = null
                    }
                }
            }
            try {
                synchronized(lock) { activeCallback = callback }
                connectivityManager.requestNetwork(request, callback, REQUEST_TIMEOUT_MS)
            } catch (error: Throwable) {
                synchronized(lock) {
                    if (activeCallback === callback) activeCallback = null
                }
                if (continuation.isActive) {
                    if (error is CancellationException) continuation.cancel(error)
                    else continuation.resumeWithException(
                        IOException("连接仪表 AP 失败：${error.localizedMessage ?: error.javaClass.simpleName}", error),
                    )
                }
                return@suspendCancellableCoroutine
            }
            continuation.invokeOnCancellation {
                synchronized(lock) {
                    if (activeCallback === callback) {
                        runCatching { connectivityManager.unregisterNetworkCallback(callback) }
                        activeCallback = null
                        activeNetwork = null
                    }
                }
            }
        }
    }

    override fun close() {
        val callback = synchronized(lock) {
            activeCallback.also {
                activeCallback = null
                activeNetwork = null
            }
        }
        callback?.let { runCatching { connectivityManager.unregisterNetworkCallback(it) } }
    }

    private companion object {
        const val REQUEST_TIMEOUT_MS = 30_000
    }
}
