package io.github.hypercar.iap2

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.PhoneLookup
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal data class Iap2ContactFields(val addressBookId: String?, val label: String?)

internal fun Iap2ContactFields.confirmedByCallLog(lookupUri: String?): Iap2ContactFields? {
    val uri = lookupUri?.let { runCatching { URI(it) }.getOrNull() } ?: return null
    if (uri.scheme != "content" || uri.rawAuthority != "com.android.contacts" ||
        uri.rawQuery != null || uri.rawFragment != null) return null
    val path = uri.rawPath.split('/')
    if (path.size !in 4..5 || path[1] != "contacts" || path[2] != "lookup" ||
        (path.size == 5 && (path[4].toLongOrNull() ?: 0L) <= 0L)) return null
    val loggedId = iap2AddressBookId(path[3]) ?: return null
    return takeIf { addressBookId == loggedId }
}

internal data class Iap2ContactCandidate(
    val lookupKey: String?, val number: String?, val normalizedNumber: String?, val label: String?,
)

private val contactNumberPattern = Regex("""\+?[0-9]{1,32}""")

internal fun iap2ContactNumberKey(number: String?): String? =
    number?.filterNot { it.isWhitespace() || it in "-()." }?.takeIf(contactNumberPattern::matches)

internal fun iap2AddressBookId(lookupKey: String?): String? = lookupKey?.takeIf(String::isNotBlank)?.let {
    // The ContactsProvider lookup key may contain account information.
    val digest = MessageDigest.getInstance("SHA-256").digest("HyperCar contact\u0000$it".encodeToByteArray())
    Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
}

internal fun resolveIap2Contact(number: String, candidates: List<Iap2ContactCandidate>): Iap2ContactFields? {
    val key = iap2ContactNumberKey(number) ?: return null
    val matches = candidates.filter {
        key == iap2ContactNumberKey(it.number) || key == iap2ContactNumberKey(it.normalizedNumber)
    }
    val contact = matches.map { it.lookupKey }.distinct().singleOrNull() ?: return null
    val id = iap2AddressBookId(contact) ?: return null
    return Iap2ContactFields(id, matches.mapNotNull { it.label }.distinct().singleOrNull())
}

internal object Iap2AndroidContacts {
    fun canRead(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    fun lookup(context: Context, number: String): Iap2ContactFields? {
        if (!canRead(context)) return null
        val key = iap2ContactNumberKey(number) ?: return null
        val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(key))
        val projection = arrayOf(PhoneLookup.LOOKUP_KEY, PhoneLookup.NUMBER, PhoneLookup.NORMALIZED_NUMBER,
            PhoneLookup.TYPE, PhoneLookup.LABEL)
        return runCatching {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                val rows = buildList {
                    while (cursor.moveToNext()) {
                        if (size == LOOKUP_LIMIT) return@use null
                        add(Iap2ContactCandidate(cursor.getString(0), cursor.getString(1), cursor.getString(2),
                            label(context, cursor.takeUnless { it.isNull(3) }?.getInt(3), cursor.getString(4))))
                    }
                }
                resolveIap2Contact(key, rows)
            }
        }.getOrNull()
    }

    fun label(context: Context, type: Int?, custom: String?): String? {
        val kind = type ?: return null
        val label = when (kind) {
            Phone.TYPE_CUSTOM -> custom
            in Phone.TYPE_HOME..Phone.TYPE_MMS -> Phone.getTypeLabel(context.resources, kind, null).toString()
            else -> null
        }
        return label?.filterNot(Char::isISOControl)?.trim()?.take(64)?.trimEnd { it.isHighSurrogate() }
            ?.takeIf(String::isNotEmpty)
    }

    private const val LOOKUP_LIMIT = 32
}

/** A blocked ContactsProvider must never delay a base call-state sample. */
internal class Iap2CallContacts(
    private val allowed: () -> Boolean,
    private val lookup: (String) -> Iap2ContactFields?,
) {
    constructor(context: Context, currentReceiver: () -> Boolean) : this(
        { currentReceiver() && Iap2AndroidContacts.canRead(context) },
        { Iap2AndroidContacts.lookup(context, it) },
    )

    private data class CallKey(val id: String, val number: String)
    private data class Snapshot(val keys: Set<CallKey>, val contacts: Map<String, Iap2ContactFields>, val expiresAt: Long)

    @Volatile private var requested = emptySet<CallKey>()
    @Volatile private var snapshot: Snapshot? = null
    private var job: Job? = null
    private var nextRead = 0L

    private fun Iap2CallReport.contactKey(): CallKey? {
        val callId = id ?: return null
        return iap2ContactNumberKey(number)?.let { CallKey(callId, it) }
    }

    fun refresh(scope: CoroutineScope, calls: List<Iap2CallReport>?, now: Long) {
        val keys = if (allowed()) calls.orEmpty().mapNotNull { it.contactKey() }.take(8).toSet()
            else emptySet()
        if (keys != requested) {
            requested = keys
            snapshot = null
            nextRead = 0
        }
        if (keys.isEmpty() || now < nextRead || job?.isCompleted == false) return
        val expected = requested
        nextRead = now + REFRESH_MILLIS
        job = scope.launch {
            val found = buildMap {
                for (number in expected.map { it.number }.distinct()) {
                    if (!isActive || requested !== expected || !allowed()) return@launch
                    lookup(number)?.let { put(number, it) }
                }
            }
            if (isActive && requested === expected && allowed()) {
                snapshot = Snapshot(expected, found, now + MAX_AGE_MILLIS)
            }
        }
    }

    fun enrich(calls: List<Iap2CallReport>, now: Long): List<Iap2CallReport> {
        val known = snapshot?.takeIf { it.keys === requested && it.expiresAt > now && it.contacts.isNotEmpty() }
            ?: return calls
        if (!allowed()) return calls
        return calls.map { call ->
            val key = call.contactKey()?.takeIf { it in known.keys }
            known.contacts[key?.number]?.let { call.copy(contact = it) } ?: call
        }
    }

    private companion object {
        const val REFRESH_MILLIS = 5_000L
        const val MAX_AGE_MILLIS = 10_000L
    }
}
