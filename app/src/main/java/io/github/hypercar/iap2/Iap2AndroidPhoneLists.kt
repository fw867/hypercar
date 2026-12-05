package io.github.hypercar.iap2

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog.Calls
import android.provider.ContactsContract.CommonDataKinds.Phone

internal object Iap2AndroidPhoneLists {
    private data class RecentCall(val entry: Iap2PhoneListEntry, val lookupUri: String?)

    fun session(context: Context?, trustedReceiver: () -> Boolean): Iap2PhoneListSubscription {
        val app = context?.applicationContext ?: return Iap2PhoneListSubscription()
        fun access(): Set<Int> = if (!trustedReceiver()) emptySet() else buildSet {
            if (app.checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED)
                add(IAP2_RECENTS)
            if (Iap2AndroidContacts.canRead(app))
                add(IAP2_FAVORITES)
        }
        return Iap2PhoneListSubscription(
            read = { wanted ->
                val allowed = access().intersect(wanted)
                Iap2PhoneLists(
                    recents = if (IAP2_RECENTS in allowed) runCatching { recents(app) }.getOrNull() else null,
                    favorites = if (IAP2_FAVORITES in allowed) runCatching { favorites(app) }.getOrNull() else null,
                )
            },
            access = ::access,
        )
    }

    private fun recents(context: Context): List<Iap2PhoneListEntry>? {
        val uri = Calls.CONTENT_URI.buildUpon().appendQueryParameter(Calls.LIMIT_PARAM_KEY, "80").build()
        val types = mapOf(Calls.INCOMING_TYPE to 1, Calls.OUTGOING_TYPE to 2, Calls.MISSED_TYPE to 3)
        val rows: List<RecentCall> = context.contentResolver.query(uri,
            arrayOf(Calls.NUMBER, Calls.CACHED_NAME, Calls.TYPE, Calls.DATE, Calls.DURATION, Calls.NUMBER_PRESENTATION,
                Calls.CACHED_LOOKUP_URI),
            "${Calls.TYPE} IN (?,?,?) AND ${Calls.NUMBER_PRESENTATION}=?",
            (types.keys.toList() + Calls.PRESENTATION_ALLOWED).map(Int::toString).toTypedArray(), Calls.DEFAULT_SORT_ORDER,
        )?.use { cursor ->
            buildList {
                while (size < 80 && cursor.moveToNext()) {
                    if (cursor.getInt(5) != Calls.PRESENTATION_ALLOWED) continue
                    val number = cursor.getString(0)?.takeIf { it.any(Char::isDigit) } ?: continue
                    val type = types[cursor.getInt(2)] ?: continue
                    val entry = Iap2PhoneListEntry(number, cursor.getString(1).orEmpty(), type,
                        (cursor.getLong(3) / 1_000).coerceAtLeast(0), cursor.getLong(4).coerceIn(0, 0xffffffffL))
                    add(RecentCall(entry, cursor.getString(6)))
                }
            }
        } ?: return null
        if (!Iap2AndroidContacts.canRead(context)) return rows.map { it.entry }
        val found = mutableMapOf<String, Iap2ContactFields?>()
        return rows.map { (entry, lookupUri) ->
            val key = iap2ContactNumberKey(entry.number)
            val contact = when {
                key == null || lookupUri.isNullOrBlank() -> null
                key in found -> found[key]
                found.size >= IAP2_PHONE_LIST_LIMIT -> null
                else -> Iap2AndroidContacts.lookup(context, key).also { found[key] = it }
            }
            entry.copy(contact = contact?.confirmedByCallLog(lookupUri))
        }
    }

    private fun favorites(context: Context): List<Iap2PhoneListEntry>? = context.contentResolver.query(
        Phone.CONTENT_URI, arrayOf(Phone.CONTACT_ID, Phone.NUMBER, Phone.DISPLAY_NAME_PRIMARY,
            Phone.LOOKUP_KEY, Phone.TYPE, Phone.LABEL),
        "${Phone.STARRED}=? AND ${Phone.NUMBER} IS NOT NULL", arrayOf("1"),
        "${Phone.SORT_KEY_PRIMARY} ASC, ${Phone.CONTACT_ID} ASC, ${Phone.IS_SUPER_PRIMARY} DESC, ${Phone.IS_PRIMARY} DESC",
    )?.use { cursor ->
        val seen = mutableSetOf<Long>()
        buildList {
            while (size < IAP2_PHONE_LIST_LIMIT && cursor.moveToNext()) {
                val number = cursor.getString(1)?.takeIf { it.any(Char::isDigit) } ?: continue
                if (seen.add(cursor.getLong(0))) {
                    val id = iap2AddressBookId(cursor.getString(3))
                    val label = Iap2AndroidContacts.label(context, cursor.takeUnless { it.isNull(4) }?.getInt(4),
                        cursor.getString(5))
                    add(Iap2PhoneListEntry(number, cursor.getString(2).orEmpty(), contact = Iap2ContactFields(id, label)))
                }
            }
        }
    }
}
