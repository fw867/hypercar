package io.github.hypercar.iap2

import io.github.hypercar.net.CarWifiRequestIdentity
import io.github.hypercar.net.RawWpaKey
import java.util.Locale

/** Credential history belongs to a connection attempt, even when RFCOMM has to reconnect. */
class Iap2WifiCredentialHistory {
    private val receivers = HashMap<String, Receiver>()

    @Synchronized
    internal fun forReceiver(address: String?): Receiver {
        val key = address?.takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT) ?: return Receiver()
        return receivers.getOrPut(key, ::Receiver)
    }

    class Receiver internal constructor() {
        private data class RetiredRequest(val securityType: Int?, val bssid: String?, val transitionSae: Boolean)

        private class Hotspot(var credential: Iap2Messages.WifiConfiguration? = null) {
            val supersededCredentials = HashMap<String, Iap2Messages.WifiConfiguration?>()
            val supersededSecurity = HashMap<String, MutableSet<Int>>()
            val cacheBindings = HashSet<CacheBinding>()
            val cachePasswordsReplacedByDifferentSsid = HashSet<String>()
            val retiredRecoveryRequests = HashMap<String, MutableSet<RetiredRequest>>()
            var start: Iap2Messages.StartSession? = null
        }

        internal class CacheBinding(val ssid: String, password: String) {
            val password = RawWpaKey.canonical(password)
        }

        private fun Iap2Messages.WifiConfiguration.normalized(): Iap2Messages.WifiConfiguration {
            val key = RawWpaKey.canonical(passphrase)
            return if (key == passphrase) this else copy(passphrase = key)
        }

        internal data class Resolution(
            val start: Iap2Messages.StartSession,
            val credential: Iap2Messages.WifiConfiguration?,
            val replayedPassword: Boolean = false,
        )

        private val hotspots = HashMap<String, Hotspot>()
        private var activeSsid: String? = null

        @Synchronized
        internal fun beginCacheBinding(ssid: String, password: String): CacheBinding =
            CacheBinding(ssid, password).also { hotspots.getOrPut(ssid, ::Hotspot).cacheBindings.add(it) }

        @Synchronized
        internal fun finishCacheBinding(binding: CacheBinding, bound: Boolean) {
            val hotspot = hotspots[binding.ssid] ?: return
            if (hotspot.cacheBindings.remove(binding) && bound) rememberAppliedCache(binding.ssid, binding.password)
        }

        @Synchronized
        internal fun rememberAppliedCache(ssid: String, password: String) {
            val hotspot = hotspots.getOrPut(ssid, ::Hotspot)
            // The cache supplies a historical password. Bluetooth supplies the current configuration.
            val key = RawWpaKey.canonical(password)
            if (hotspot.credential?.passphrase != key) hotspot.supersededCredentials.putIfAbsent(key, null)
        }

        @Synchronized
        internal fun remember(reported: Iap2Messages.WifiConfiguration) {
            val credential = resolveLegacy(reported) ?: return
            val hotspot = hotspots.getOrPut(credential.ssid, ::Hotspot)
            // A 0x5703 can supersede the cached password before the cache ever binds.
            for ((ssid, entry) in hotspots) {
                for (binding in entry.cacheBindings) {
                    if (ssid != credential.ssid) entry.cachePasswordsReplacedByDifferentSsid.add(binding.password)
                    else if (binding.password != credential.passphrase) entry.supersededCredentials.putIfAbsent(binding.password, null)
                }
            }
            rememberCurrent(hotspot, credential, trackSecurityChange = true)
            activeSsid = credential.ssid
        }

        private fun rememberCurrent(hotspot: Hotspot, credential: Iap2Messages.WifiConfiguration, trackSecurityChange: Boolean = false) {
            val previous = hotspot.credential
            if (previous?.matchesCredentials(credential) != true || activeSsid != credential.ssid ||
                credential.bssid != previous.bssid) {
                hotspot.start = hotspot.start?.copy(airPlayPort = 0, ipAddresses = emptyList(), airplayRouteBinding = null)
            }
            if (previous != null && !previous.matchesCredentials(credential)) {
                if (previous.passphrase != credential.passphrase) hotspot.supersededCredentials[previous.passphrase] = previous
                else if (trackSecurityChange) hotspot.supersededSecurity.getOrPut(previous.passphrase, ::HashSet).add(previous.securityType)
            }
            hotspot.supersededCredentials.remove(credential.passphrase)
            hotspot.supersededSecurity[credential.passphrase]?.removeAll {
                credential.matchesCredentials(credential.copy(securityType = it))
            }
            hotspot.cachePasswordsReplacedByDifferentSsid.remove(credential.passphrase)
            hotspot.credential = credential
        }

        private fun inheritReportedDetails(reported: Iap2Messages.WifiConfiguration,
            current: Iap2Messages.WifiConfiguration?): Iap2Messages.WifiConfiguration {
            if (current == null || reported.ssid != current.ssid || reported.passphrase != current.passphrase ||
                (reported.bssid != null && current.bssid != null && reported.bssid != current.bssid)) return reported
            return reported.copy(
                securityType = if (reported.securityTypeDeclared) reported.securityType else current.securityType,
                securityTypeDeclared = reported.securityTypeDeclared || current.securityTypeDeclared,
            )
        }

        private fun isSupersededSecurity(credential: Iap2Messages.WifiConfiguration, hotspot: Hotspot?): Boolean {
            val current = hotspot?.credential ?: return false
            return current.passphrase == credential.passphrase && !current.matchesCredentials(credential) &&
                hotspot.supersededSecurity[credential.passphrase]?.any {
                    credential.matchesCredentials(credential.copy(securityType = it))
                } == true
        }

        @Synchronized
        internal fun resolveLegacy(reported: Iap2Messages.WifiConfiguration,
            currentWifi: Iap2Messages.WifiConfiguration? = null): Iap2Messages.WifiConfiguration? {
            val hotspot = hotspots[reported.ssid]
            val current = hotspot?.credential ?: currentWifi?.normalized()
            val credential = inheritReportedDetails(reported.normalized(), current)
            if (isRetiredRecoveryCredential(credential.ssid, credential.passphrase, credential.securityType, credential.bssid) ||
                isSupersededSecurity(credential, hotspot)) return null
            if (hotspot != null && current != null && current.passphrase != credential.passphrase &&
                credential.passphrase in hotspot.supersededCredentials) return null
            if (credential.ssid != activeSsid &&
                hotspot?.cachePasswordsReplacedByDifferentSsid?.contains(credential.passphrase) == true) return null
            return credential
        }

        @Synchronized
        internal fun restoreSelected(ssid: String, password: String, lost: CarWifiRequestIdentity? = null,
            securityType: Int? = null, channel: Int? = null, bssid: String? = null) {
            if (isRetiredRecoveryCredential(ssid, password, securityType, bssid)) return
            val hotspot = hotspots[ssid] ?: return
            val key = RawWpaKey.canonical(password)
            val selected = hotspot.credential?.takeIf { it.passphrase == key }
                ?: hotspot.supersededCredentials[key] ?: return
            rememberCurrent(hotspot, selected.copy(securityType = securityType ?: selected.securityType,
                channel = channel ?: selected.channel, bssid = bssid))
            if (lost != null && !lost.matchesRecoveryRequest(ssid, password, securityType ?: selected.securityType, bssid)) {
                retireRecoveryCredential(lost)
            }
            activeSsid = ssid
        }

        internal fun retireRecoveryCredential(ssid: String, password: String, securityType: Int? = null, bssid: String? = null) =
            retireRecoveryCredential(CarWifiRequestIdentity(ssid, password, securityType, bssid))

        @Synchronized
        internal fun retireRecoveryCredential(lost: CarWifiRequestIdentity) {
            hotspots.getOrPut(lost.ssid, ::Hotspot).retiredRecoveryRequests.getOrPut(RawWpaKey.canonical(lost.passphrase), ::HashSet)
                .add(RetiredRequest(lost.securityType, lost.bssid, lost.transitionSae))
        }

        @Synchronized
        internal fun isRetiredRecoveryCredential(ssid: String, password: String, securityType: Int? = null,
            bssid: String? = null): Boolean =
            hotspots[ssid]?.retiredRecoveryRequests?.get(RawWpaKey.canonical(password))?.any { previous ->
                CarWifiRequestIdentity(ssid, password, previous.securityType, previous.bssid, previous.transitionSae)
                    .matchesRecoveryRequest(ssid, password, securityType, bssid)
            } == true

        @Synchronized
        internal fun commitStart(resolution: Resolution) {
            val credential = resolution.credential?.normalized() ?: return
            val hotspot = hotspots.getOrPut(credential.ssid, ::Hotspot)
            if (resolution.start.wirelessAp != null && !resolution.replayedPassword) {
                rememberCurrent(hotspot, credential, trackSecurityChange = true)
                activeSsid = credential.ssid
            } else if (resolution.start.partialWirelessAp?.channel != null && activeSsid == credential.ssid &&
                hotspot.credential == credential.copy(channel = 0)) {
                hotspot.credential = credential
            }
            hotspot.start = resolution.start
        }

        @Synchronized
        internal fun resolve(
            start: Iap2Messages.StartSession,
            currentWifi: Iap2Messages.WifiConfiguration?,
        ): Resolution? {
            val reported = start.wirelessAp
            if (reported == null) {
                val candidate = (hotspots[activeSsid]?.credential ?: currentWifi?.normalized())?.takeUnless {
                    isRetiredRecoveryCredential(it.ssid, it.passphrase, it.securityType, it.bssid)
                }
                val partial = start.partialWirelessAp
                if (partial == null) return Resolution(start, candidate)
                if (candidate == null || !partial.agreesWith(candidate)) return null
                return Resolution(start, partial.channel?.let { candidate.copy(channel = it) } ?: candidate)
            }
            val hotspot = hotspots[reported.ssid]
            val current = hotspot?.credential
            val ap = inheritReportedDetails(reported.normalized(), current ?: currentWifi?.normalized())
            if (isRetiredRecoveryCredential(ap.ssid, ap.passphrase, ap.securityType, ap.bssid)) return null
            if (ap.ssid != activeSsid && hotspot?.cachePasswordsReplacedByDifferentSsid?.contains(ap.passphrase) == true) return null
            if (isSupersededSecurity(ap, hotspot)) return null
            if (hotspot != null && current != null && ap.passphrase != current.passphrase &&
                (ap.passphrase in hotspot.supersededCredentials || hotspot.cacheBindings.any { it.password == ap.passphrase })) {
                val previous = hotspot.start
                val endpoint = Iap2Messages.StartSession(
                    airPlayPort = start.airPlayPort.takeIf { it > 0 } ?: previous?.airPlayPort ?: 0,
                    deviceIdentifier = previous?.deviceIdentifier,
                    publicKeyHex = previous?.publicKeyHex,
                    sourceVersion = previous?.sourceVersion,
                    ipAddresses = start.ipAddresses.ifEmpty { previous?.ipAddresses.orEmpty() },
                    wirelessAp = null,
                    sdkVersion = previous?.sdkVersion,
                    mutualAuth = previous?.mutualAuth,
                    airplayRouteBinding = previous?.airplayRouteBinding?.takeIf { start.ipAddresses.isEmpty() }
                        ?: AirplayRouteBinding(),
                    replayedWifiConfiguration = ap,
                )
                return Resolution(endpoint, current, replayedPassword = true)
            }
            return Resolution(start.copy(wirelessAp = ap), ap)
        }
    }
}
