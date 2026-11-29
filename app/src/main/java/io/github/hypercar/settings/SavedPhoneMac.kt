package io.github.hypercar.settings

import io.github.hypercar.net.PhoneIdentitySnapshot

/** A user edit, including clearing the field, ends all pending automatic writes. */
internal class SavedPhoneMac(
    private val read: () -> String?,
    private val write: (String?) -> Unit,
    private val readExplicit: () -> Boolean = { true },
    private val writeExplicit: (String?) -> Unit = write,
) {
    private var revision = 0L
    data class Selection(val address: String?, val revision: Long, val explicit: Boolean = true)

    @Synchronized fun ticket(): Long = revision
    @Synchronized fun selection(): Selection = Selection(read(), revision, readExplicit())

    @Synchronized fun edit(value: String?) {
        revision++
        writeExplicit(PhoneIdentitySnapshot.normalize(value))
    }

    @Synchronized fun rememberForRevision(ticket: Long, remember: () -> Boolean): Boolean =
        revision == ticket && remember()

    @Synchronized fun remember(ticket: Long, address: String?): Boolean {
        val valid = PhoneIdentitySnapshot.normalize(address) ?: return false
        if (revision != ticket || read() != null) return false
        write(valid)
        return true
    }
}
