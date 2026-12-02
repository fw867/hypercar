package io.github.hypercar.settings

import io.github.hypercar.net.PhoneIdentitySnapshot

internal enum class PhoneMacSource {
    EXPLICIT, HARDWARE, GENERATED, HISTORY;

    companion object {
        fun stored(value: String?): PhoneMacSource = entries.firstOrNull { it.name == value } ?: HISTORY
    }
}

internal data class ConfirmedPhoneMac(val address: String, val source: PhoneMacSource, val controllerMatched: Boolean)

/** A user edit, including clearing the field, ends all pending automatic writes. */
internal class SavedPhoneMac(
    private val read: () -> String?,
    private val writeExplicit: (String?) -> Unit,
    private val readSelection: (String?, Long) -> Selection = { value, revision -> Selection(value, revision) },
    private val writeAutomatic: (String, PhoneMacSource) -> Unit = { value, _ -> writeExplicit(value) },
) {
    private var revision = 0L
    data class Selection(
        val address: String?,
        val revision: Long,
        val explicit: Boolean = true,
        val source: PhoneMacSource = if (explicit) PhoneMacSource.EXPLICIT else PhoneMacSource.HISTORY,
    ) {
        constructor(address: String?, revision: Long, source: PhoneMacSource) :
            this(address, revision, source == PhoneMacSource.EXPLICIT, source)
    }

    @Synchronized fun ticket(): Long = revision
    @Synchronized fun selection(): Selection = readSelection(read(), revision)

    @Synchronized fun edit(value: String?) {
        revision++
        writeExplicit(PhoneIdentitySnapshot.normalize(value))
    }

    @Synchronized fun rememberForRevision(ticket: Long, remember: () -> Boolean): Boolean =
        revision == ticket && remember()

    @Synchronized fun remember(ticket: Long, address: String?, source: PhoneMacSource = PhoneMacSource.HARDWARE): Boolean {
        val valid = PhoneIdentitySnapshot.normalize(address) ?: return false
        if (revision != ticket || read() != null) return false
        writeAutomatic(valid, if (source == PhoneMacSource.EXPLICIT) PhoneMacSource.HISTORY else source)
        return true
    }
}
