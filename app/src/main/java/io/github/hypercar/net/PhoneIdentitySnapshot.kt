package io.github.hypercar.net

import io.github.hypercar.settings.PhoneMacSource
import io.github.hypercar.settings.SavedPhoneMac
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** Share transport identities within one round, with independent pins for known ID8.5 receivers. */
internal class PhoneIdentitySnapshot(
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val rememberHardwareMac: (Long, String) -> Unit = { _, _ -> },
    private val onBudgetExpired: (Long) -> Unit = {},
    private val readId85HardwareMac: () -> String? = { null },
    private val rememberId85HardwareMac: (Long, String) -> Unit = { _, _ -> },
) {
    data class Identity(
        val address: String, val settingsRevision: Long, val confirmedReceiver: String? = null,
        val source: PhoneMacSource = PhoneMacSource.HISTORY, val controllerMatched: Boolean = false,
    )
    data class CarConfirmation(
        val receiver: String, val address: String,
        val source: PhoneMacSource = PhoneMacSource.HISTORY, val controllerMatched: Boolean = false,
    )

    private class Round {
        val gate = Mutex()
        var deadline: Long? = null
        var selection: SavedPhoneMac.Selection? = null
        var identity: Identity? = null
        val receiverIdentities = mutableMapOf<String?, Identity>()
        var observedHardware: Identity? = null
        @Volatile var pinned = false
    }

    @Volatile private var round = Round()
    @Synchronized fun invalidate() { round = Round() }

    /** The adopted RFCOMM socket has already selected its transport ID in the retiring round. */
    @Synchronized fun invalidateForRfcomm(receiver: String?) {
        val key = receiver?.let(::receiverKey)
        val retiring = round
        round = Round().also { fresh ->
            retiring.receiverIdentities[key]?.let { fresh.receiverIdentities[key] = it }
        }
    }

    suspend fun prefetch(selection: () -> SavedPhoneMac.Selection, provider: suspend () -> String?): String? =
        select(selection, provider, fallback = null)?.address

    suspend fun pinForReceiver(
        receiver: String?,
        selection: () -> SavedPhoneMac.Selection, provider: suspend () -> String?,
        stable: () -> String, confirmation: () -> CarConfirmation?,
    ): Identity {
        val current = round
        val key = receiver?.let(::receiverKey)
        currentCoroutineContext().ensureActive()
        val ticket = synchronized(this) {
            checkCurrent(current)
            current.receiverIdentities[key]?.let { return it }
            val selected = selection()
            id85Identity(current, selected, confirmation(), key, stable = null)?.let {
                current.receiverIdentities[key] = it
                return it
            }
            selected.revision
        }
        observeId85Hardware(current, selection, provider)
        currentCoroutineContext().ensureActive()
        return synchronized(this) {
            checkCurrent(current)
            current.receiverIdentities.getOrPut(key) {
                val latest = selection()
                val identity = checkNotNull(id85Identity(current, latest, confirmation(), key, stable))
                if (identity.source == PhoneMacSource.GENERATED && current.deadline?.let { nowMillis() >= it } == true)
                    onBudgetExpired(MAC_QUERY_BUDGET_MS)
                if (latest.address == null && latest.revision != ticket) identity.copy(settingsRevision = ticket)
                else identity
            }
        }
    }

    suspend fun prefetchForId85(selection: () -> SavedPhoneMac.Selection, provider: suspend () -> String?): String? =
        observeId85Hardware(round, selection, provider)

    suspend fun pin(selection: () -> SavedPhoneMac.Selection, provider: suspend () -> String?, stable: () -> String): Identity =
        checkNotNull(select(selection, provider, stable)) { "No valid stable phone identity" }

    /** Wi-Fi publication must use a current pin, saved ID, or local fallback without waiting for lookup. */
    @Synchronized fun pinWithoutLookup(
        receiver: String?, selection: () -> SavedPhoneMac.Selection, stable: () -> String,
        id85: Boolean = receiver != null, confirmation: () -> CarConfirmation?,
    ): Identity {
        val current = round
        if (id85) {
            val key = receiver?.let(::receiverKey)
            return current.receiverIdentities.getOrPut(key) {
                checkNotNull(id85Identity(current, selection(), confirmation(), key, stable))
            }
        }
        if (current.pinned) return checkNotNull(current.identity)
        val selected = selection()
        val identity = normalize(selected.address)?.let { Identity(it, selected.revision, source = selected.source) }
            ?: current.identity?.takeIf { current.selection == selected }
            ?: Identity(checkNotNull(normalize(stable())), selected.revision, source = PhoneMacSource.GENERATED)
        current.selection = selected
        current.identity = identity
        current.pinned = true
        return identity
    }

    @Synchronized fun withReceiverIdentity(receiver: String, expected: Identity, action: () -> Boolean): Boolean =
        round.receiverIdentities[receiverKey(receiver)] === expected && action()

    /** A null stable provider requests a decisive candidate before waiting on the controller. */
    private fun id85Identity(
        current: Round, selected: SavedPhoneMac.Selection, confirmation: CarConfirmation?, key: String?,
        stable: (() -> String)?,
    ): Identity? {
        val hardware = knownId85Hardware(current, selected)
        val saved = normalize(selected.address)?.let {
            Identity(it, selected.revision, source = selected.source, controllerMatched = it == hardware)
        }
        if (selected.explicit && saved != null) return saved
        // A previously successful manual address has authority only while the user override is active.
        val confirmed = confirmation?.takeIf { it.source != PhoneMacSource.EXPLICIT && receiverKey(it.receiver) == key }?.let { record ->
            normalize(record.address)?.let {
                Identity(it, selected.revision, record.receiver, record.source, record.controllerMatched || it == hardware)
            }
        }
        if (confirmed != null) {
            if (confirmed.source != PhoneMacSource.GENERATED || confirmed.controllerMatched) return confirmed
        } else if (saved != null && saved.source != PhoneMacSource.GENERATED && saved.source != PhoneMacSource.HARDWARE) {
            return saved
        }
        if (hardware != null) return Identity(hardware, selected.revision, source = PhoneMacSource.HARDWARE, controllerMatched = true)
        if (stable == null) return null
        return confirmed ?: saved ?: Identity(checkNotNull(normalize(stable())), selected.revision, source = PhoneMacSource.GENERATED)
    }

    private fun knownId85Hardware(current: Round, selected: SavedPhoneMac.Selection): String? =
        current.observedHardware?.takeIf { it.settingsRevision == selected.revision }?.address
            ?: normalize(readId85HardwareMac())
            ?: normalize(selected.address).takeIf { selected.source == PhoneMacSource.HARDWARE }

    /** Keep the observation even when Wi-Fi publishes a fallback while the lookup is running. */
    private suspend fun observeId85Hardware(
        current: Round, selection: () -> SavedPhoneMac.Selection, provider: suspend () -> String?,
    ): String? = current.gate.withLock {
        currentCoroutineContext().ensureActive()
        val ticket = synchronized(this) {
            checkCurrent(current)
            val selected = selection()
            knownId85Hardware(current, selected)?.let { return@withLock it }
            selected.revision
        }
        val queried = query(current, provider)
        currentCoroutineContext().ensureActive()
        synchronized(this) {
            checkCurrent(current)
            if (selection().revision != ticket || queried == null || nowMillis() >= checkNotNull(current.deadline)) null
            else {
                rememberId85HardwareMac(ticket, queried)
                current.observedHardware = Identity(queried, ticket, source = PhoneMacSource.HARDWARE, controllerMatched = true)
                queried
            }
        }
    }

    private suspend fun select(readSelection: () -> SavedPhoneMac.Selection, provider: suspend () -> String?,
                               fallback: (() -> String)?, current: Round = round): Identity? {
        currentCoroutineContext().ensureActive()
        if (current.pinned) return synchronized(this) {
            checkCurrent(current)
            current.identity
        }
        return current.gate.withLock {
            currentCoroutineContext().ensureActive()
            checkCurrent(current)
            if (current.pinned) return@withLock current.identity
            val selection = readSelection()
            val cached = current.identity?.address.takeIf { current.selection == selection }
            val known = normalize(selection.address) ?: cached
            val queried = if (known == null) query(current, provider) else null

            currentCoroutineContext().ensureActive()
            synchronized(this) {
                checkCurrent(current)
                if (current.pinned) return@synchronized current.identity
                val deadline = current.deadline
                val expired = deadline != null && nowMillis() >= deadline
                val accepted = queried.takeUnless { expired }
                if (accepted != null) rememberHardwareMac(selection.revision, accepted)
                val latest = readSelection()
                val candidate = (known ?: accepted).takeIf { selection.revision == latest.revision }
                val address = latest.address ?: candidate ?: normalize(fallback?.invoke())
                // A clear during lookup also revokes this attempt's first-frame auto-save.
                val revision = if (latest.address != null) latest.revision else selection.revision
                current.selection = latest
                val source = when {
                    latest.address != null -> latest.source
                    candidate != null -> if (accepted != null) PhoneMacSource.HARDWARE else current.identity?.source ?: selection.source
                    else -> PhoneMacSource.GENERATED
                }
                current.identity = address?.let { Identity(it, revision, source = source) }
                current.pinned = fallback != null && current.identity != null
                if (current.pinned && expired && latest.address == null && candidate == null)
                    onBudgetExpired(MAC_QUERY_BUDGET_MS)
                current.identity
            }
        }
    }

    private suspend fun query(current: Round, provider: suspend () -> String?): String? {
        val now = nowMillis()
        val deadline = current.deadline ?: (now + MAC_QUERY_BUDGET_MS).also { current.deadline = it }
        return try {
            withTimeoutOrNull(deadline - now) { normalize(provider()) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private fun checkCurrent(expected: Round) {
        if (round !== expected) throw CancellationException("Phone identity snapshot invalidated")
    }

    companion object {
        private const val MAC_QUERY_BUDGET_MS = 2_000L

        private fun receiverKey(receiver: String): String = receiver.trim().uppercase(Locale.ROOT)

        fun normalize(value: String?): String? {
            val address = value?.trim()?.uppercase(Locale.ROOT) ?: return null
            if (!Regex("[0-9A-F]{2}(:[0-9A-F]{2}){5}").matches(address)) return null
            if (address in setOf("02:00:00:00:00:00", "00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF")) return null
            if (address.take(2).toInt(16) and 1 != 0) return null
            return address
        }
    }
}
