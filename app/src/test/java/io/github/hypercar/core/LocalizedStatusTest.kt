package io.github.hypercar.core

import io.github.hypercar.R
import io.github.hypercar.net.SpecifierJoinFailure
import io.github.hypercar.yadea.YadeaInstrumentNetwork
import io.github.hypercar.yadea.YadeaRouteText
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class LocalizedStatusTest {
    private fun resources(folder: String): StatusStrings {
        val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
        val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val labels = buildMap {
            for (file in listOf("status_strings.xml", "phone_strings.xml")) {
                val nodes = parser.parse(res.resolve("$folder/$file")).getElementsByTagName("string")
                for (i in 0 until nodes.length) {
                    val node = nodes.item(i) as Element
                    put(R.string::class.java.getField(node.getAttribute("name")).getInt(null),
                        node.textContent.removeSurrounding("\""))
                }
            }
        }
        return StatusStrings { id, args -> String.format(Locale.ROOT, labels.getValue(id), *args) }
    }

    @Test fun nestedErrorsRetainThePlatformDetailAndTranslateAtRenderTime() {
        val error = "投屏中断：" + YadeaInstrumentNetwork.Ping.NoReply.message +
            "无法连接仪表投屏端口 TCP 8888（Bluetooth 张三: ECONNREFUSED）"
        assertEquals(error, error.localizedStatus(resources("values-b+zh+Hans")))
        assertEquals("Projection interrupted: No ping reply. Check the cluster IP and phone Wi-Fi. " +
            "Cannot connect to the cluster on TCP port 8888 (Bluetooth 张三: ECONNREFUSED)",
            error.localizedStatus(resources("values")))
    }

    @Test fun receiverWifiFailureRetainsTheCauseEvidenceAndRecoveryInstructions() {
        val error = "车机热点入网失败：" + SpecifierJoinFailure.describe(30_123, 30_000, true, true)
        assertEquals(error, error.localizedStatus(resources("values-b+zh+Hans")))
        val english = error.localizedStatus(resources("values"))
        assertTrue(english.contains("timed out (30123 ms, onUnavailable=true)"))
        assertTrue(english.contains("connect in Wi-Fi settings and try again"))
    }

    @Test fun sessionErrorTranslatesTheNestedHotspotFailureAndPreservesExternalDetail() {
        val error = "会话异常: 车机热点入网失败：requestNetwork 抛异常：平台 detail: denied"
        assertEquals("Session error: Could not join the receiver hotspot: Network request failed: 平台 detail: denied",
            error.localizedStatus(resources("values")))
        assertEquals(error, error.localizedStatus(resources("values-b+zh+Hans")))
    }

    @Test fun mixedAudioRoutesPreserveUserNamesEvenWhenTheyLookLikeStatusMessages() {
        val name = YadeaRouteText(R.string.status_audio_device_name, "手机扬声器")
        val route = YadeaRouteText(R.string.status_audio_lanes, name, YadeaRouteText(R.string.status_audio_actual,
            YadeaRouteText(R.string.status_audio_other, name), YadeaRouteText(R.string.status_speaker)))
        assertEquals("Media: 手机扬声器 · Prompts: Audio was not routed to 手机扬声器. Actual output: Phone speaker",
            route.resolve(resources("values")))
        assertEquals("媒体：手机扬声器 · 提示音：未路由到手机扬声器，实际输出：手机扬声器",
            route.resolve(resources("values-b+zh+Hans")))
    }

    @Test fun nestedArbitraryFailureTextHasBoundedParsingDepth() {
        val prefix = "投屏中断："
        val detail = prefix.repeat(10_000) + "unexpected detail"
        assertEquals("Projection interrupted: ".repeat(3) + detail.removePrefix(prefix.repeat(3)),
            detail.localizedStatus(resources("values")))
    }
}
