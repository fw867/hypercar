package io.github.hypercar.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class Iap2DeviceUuidTest {
    @Test fun nonBmwHandoffCanAcquireTheSameScopedIdentity() {
        val first = Iap2DeviceUuid.link()
        val second = Iap2DeviceUuid.link()
        try { assertEquals(first.connect(), second.connect()) } finally { first.close(); second.close() }
    }

    @Test fun greetingsUseDeviceLanguageAndTheActualDaylightOffsetInMinutes() {
        assertEquals("de", Iap2Csm.parseParams(Iap2Messages.deviceLanguage(java.util.Locale.GERMANY)).single().asStringOrNull())
        val time = java.time.Instant.parse("2026-12-01T12:00:00Z")
        fun fields(zone: String) = Iap2Csm.parseParams(Iap2Messages.deviceTime(time, java.time.ZoneId.of(zone)))
        assertEquals(30, fields("Australia/Lord_Howe").single { it.id == 2 }.value.single().toInt())
        assertEquals(0, fields("Asia/Shanghai").single { it.id == 2 }.value.single().toInt())
    }
    @Test fun wireLanguageUsesSystemLanguageWithAnAppLocaleOverride() {
        val original = Iap2Messages.systemLanguage
        try {
            Iap2Messages.systemLanguage = java.util.Locale.JAPAN
            val field = Iap2Csm.parseParams(Iap2Messages.deviceLanguage()).single()
            assertEquals("ja", field.asStringOrNull())
        } finally {
            Iap2Messages.systemLanguage = original
        }
    }

    private var now = 100L
    private var next = 0
    private var saved: String? = null
    private var boot = 7
    private var previousExitAge: Long? = null

    private fun store(pid: Int = 1) = Iap2DeviceUuidStore(
        now = { now }, randomUuid = { "00000000-0000-4000-8000-%012d".format(++next) },
        bootCount = { boot }, pid = pid, read = { saved }, write = { saved = it },
        exitAgeMs = { previousExitAge }
    )

    @Test fun handoffReauthenticationAndLateCloseKeepTheCurrentUuid() {
        val ids = store()
        val bt = ids.link()
        val first = bt.connect()
        val wifi = ids.link()
        now += 80_000
        assertEquals(first, wifi.connect())
        bt.close()
        now += 90_000
        assertEquals(first, wifi.connect())
        bt.close()
        wifi.close()
        now += 59_999
        val nextBt = ids.link()
        assertEquals(first, nextBt.connect())
        wifi.close()
        now += 120_000
        assertEquals(first, nextBt.connect())
        nextBt.close()
        now += 60_000
        assertNotEquals(first, ids.link().connect())
    }

    @Test fun unusedLinkDoesNotKeepAnExpiredUuidAlive() {
        val ids = store()
        val bt = ids.link()
        val first = bt.connect()
        val idle = ids.link()
        bt.close()
        now += 60_000
        assertNotEquals(first, idle.connect())
    }

    @Test fun restartDuringGraceRetainsUuidButExpiredOrLegacyRecordsAreIgnored() {
        val link = store().link()
        val first = link.connect()
        link.close()
        val disconnected = saved
        now += 59_999
        assertEquals(first, store(2).link().connect())
        saved = disconnected
        now++
        assertNotEquals(first, store(3).link().connect())
        saved = first
        assertNotEquals(first, store(4).link().connect())
    }

    @Test fun processDeathWhileConnectedUsesExitTimeAndRejectsARecordFromAnotherBoot() {
        val first = store().link().connect()
        val active = saved
        now += 300_000
        previousExitAge = 1_000
        assertEquals(first, store(2).link().connect())
        saved = active
        previousExitAge = 60_000
        assertNotEquals(first, store(3).link().connect())
        saved = active
        previousExitAge = 100
        boot++
        assertNotEquals(first, store(4).link().connect())
    }

    @Test fun missingProcessExitTimeOnlyReusesAProvablyRecentConnection() {
        val first = store().link().connect()
        val active = saved
        now += 59_999
        assertEquals(first, store(2).link().connect())
        saved = active
        now++
        assertNotEquals(first, store(3).link().connect())
    }
}
