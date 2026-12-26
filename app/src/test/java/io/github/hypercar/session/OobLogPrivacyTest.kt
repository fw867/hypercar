package io.github.hypercar.session

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OobLogPrivacyTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun knownMessageIdsAndJoinedRecordsCannotHideAPairingDump() {
        val dir = temp.newFolder()
        val normal = "BT: iap2 0x4c00 原始体=1234"
        val sensitive = "BT: iap2 0x00B2 原始体（前 32/40 字节）=dead0123"
        val fragment = "LINK: 会话 2 数据 7B 已 ACK 未处理（EA/私有通道）=fedcba"
        File(dir, "hypercar-session.log").writeText("$normal$sensitive\n$sensitive$fragment\n$fragment$sensitive\n")
        SessionLogFile(dir).use { log ->
            val rows = log.history()
            assertEquals(3, rows.size)
            assertEquals("BT: iap2 0x4c00 原始体=[已脱敏]", rows.first())
            assertEquals(rows, log.export())
            assertFalse(rows.any { "dead0123" in it || "fedcba" in it })
        }
    }

    @Test fun clippedMarkersAndDetachedHexTailsStayHiddenAcrossRotationAndExport() {
        val dir = temp.newFolder()
        val secret = "00112233" + "aabbccdd".repeat(3)
        val prefixes = listOf(
            "BT: iap2 0x00b2 原始体（前 96/120 字节）=",
            "LINK: 会话 8 数据 28B 已 ACK 未处理（EA/私有通道）=",
            "BT: iap2 0x4c00 原始体=",
        )
        val tails = prefixes.flatMap { prefix ->
            val bytes = prefix.encodeToByteArray()
            (0..bytes.size).map { bytes.decodeToString(it) + secret }
        }
        val joined = listOf(secret + "BT: reconnect", "12:12:00.005  =" + secret + "app restarted")
        File(dir, "hypercar-session.log.1").writeText((tails + joined).joinToString("\n"))
        val normal = "14:10:00.024  iap2 0x4c00 bytes=12345678 延时（毫秒）=123456"
        File(dir, "hypercar-session.log").writeText("14:10:00.023  $secret…\n$normal\n12345678\n")
        SessionLogFile(dir).use { log ->
            val rows = log.history()
            assertTrue(normal in rows && "12345678" in rows)
            assertFalse(rows.any { "aabbccdd" in it })
            assertEquals(rows, log.export())
            assertFalse("aabbccdd" in feedbackExcerpt(tails))
            assertFalse("aabbccdd" in HyperCarRepo.formatExportLogText("test", "test", "test", tails))
        }
    }

    @Test fun crashBackupRedactsBeforeWritingAndRetainsSeparateErrorIdsAfterAnInterruptedLine() {
        val dir = temp.newFolder()
        val secret = "aabbccddeeff11223344556677889900"
        val current = File(dir, "hypercar-session.log")
        current.writeText("iap2 0x00b2 原始体=badf00d")
        val errors = listOf(1L, 2L, 1L).map { sequence ->
            AsyncLogQueue.Line("failed\n$secret\nlast line", 10, 10, true,
                AsyncLogQueue.Source.CRITICAL, sequence = sequence)
        }
        SessionLogFile(dir).use {
            it.saveCrash(Thread.currentThread(), IllegalStateException("test-crash 0x00b2 原始体=$secret"), errors)
        }
        val backup = dir.listFiles()!!.single { it.name.contains(".crash-") }
        val saved = backup.readText()
        assertFalse(secret in saved)
        SessionLogFile(dir).use { log ->
            log.recoverCrash()
            backup.writeText(saved)
            log.recoverCrash()
            val rows = log.export()
            assertTrue(rows.any { "test-crash" in it && it.startsWith("!!! CRASH") })
            assertEquals(1, rows.count { it.startsWith("!!! CRASH") })
            assertEquals(2, rows.count { it.endsWith("  failed") })
            assertEquals(2, rows.count { it == "last line" })
            assertEquals(2, rows.count { it == "[已脱敏]" })
            assertFalse(rows.any { secret in it || "badf00d" in it || '\u001e' in it })
        }
    }

    @Test fun diskFailureAndFeedbackTailTruncationStillRedactBeforePublishing() {
        val marker = "abcdeffedcba"
        val dump = "iap2 0x00b2 原始体=" + marker.repeat(3000)
        val recent = listOf(dump, "ACTIVATION: RECORD 200", "OOB rx=0x00b3 peerResult=0 body=redacted")
        SessionLogFile(temp.newFolder()).use { log ->
            assertFalse(log.fallback(recent).any { marker in it })
        }
        val excerpt = feedbackExcerpt(recent)
        assertTrue("ACTIVATION: RECORD 200" in excerpt && "peerResult=0" in excerpt)
        assertFalse(marker in excerpt)
        val txt = HyperCarRepo.formatExportLogText("test", "test", "test", recent,
            report = listOf("BT: $dump"), previousMedia = listOf("previous $dump"))
        assertFalse(marker in txt)
        assertTrue("peerResult=0" in txt)
    }

    @Test fun backupImportDoesNotPersistTheRawDumpAgain() {
        val dir = temp.newFolder()
        File(dir, "hypercar-session.log.crash").writeText(
            "!!! CRASH\n!!! UNSAVED ERRORS\n\u001eHC:run:5:0\tBT: iap2 0x00b2 原始体=cafedeba\n")
        SessionLogFile(dir).use { log ->
            log.recoverCrash()
            assertFalse("cafedeba" in File(dir, "hypercar-session.log").readText())
            assertTrue(log.history().any { "0x00b2 原始体=[已脱敏]" in it })
        }
    }

    @Test fun historyAndExportHideLegacyPairingDumpsAndUnidentifiedFragments() {
        val dir = temp.newFolder()
        val marker = "d0e1f2a3b4"
        val normal = "BT: iap2 0x4c00 原始体=1234"
        File(dir, "hypercar-session.log.1").writeText(
            "09:00:00.080  BT: iap2 0x1d01 原始体=$marker\n" +
                "LINK: 会话 8 数据 28B 已 ACK 未处理（EA/私有通道）=$marker…\n$normal\n")
        File(dir, "hypercar-session.log.crash").writeText(
            "!!! CRASH\n!!! UNSAVED ERRORS\nBT: iap2 0xB2 原始体（前 96/120 字节）=$marker\n")
        SessionLogFile(dir).use { log ->
            val ids = listOf("00b0", "00b1", "00B2", "00b3", "00b4", "AA03", "5703", "4301", "7a18")
            log.appendBatch(ids.map { "BT: iap2 0x$it 原始体=$marker" }, listOf(SessionLogWriter.Important(2, 1)), 0)
            log.recoverCrash()
            val history = log.history()
            assertEquals(history, log.export())
            assertTrue("BT: iap2 0x4c00 原始体=[已脱敏]" in history)
            assertTrue(history.any { "已 ACK 未处理（内容已省略）" in it })
            assertEquals(ids.size + 3, history.count { it.endsWith("原始体=[已脱敏]") })
            assertFalse(history.any { marker in it })
            assertFalse(marker in feedbackExcerpt(history))
        }
    }
}
