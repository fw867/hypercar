package io.github.hypercar.core

import io.github.hypercar.R
import io.github.hypercar.net.CarWifiFailure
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

    @Test fun vpnHintSurvivesSessionFailureInBothLanguages() {
        val hint = io.github.hypercar.net.WifiBindRecovery.VPN_HINT
        assertEquals(hint, hint.localizedStatus(resources("values-b+zh+Hans")))
        assertTrue("会话异常: $hint".localizedStatus(resources("values")).contains("excluding HyperCar"))
    }

    @Test fun verifiedHotspotBindingRefusalIsDistinctFromJoinFailureInBothLanguages() {
        val chinese = "已连接车机热点，但 Android 拒绝为 HyperCar 绑定此网络"
        val english = "Connected to the receiver hotspot, but Android refused to bind HyperCar to this network"
        val message = CarWifiFailure.BIND_REFUSED.message
        assertEquals(chinese, message.localizedStatus(resources("values-b+zh+Hans")))
        assertEquals(english, message.localizedStatus(resources("values")))
        assertEquals("Session error: $english",
            "会话异常: $message".localizedStatus(resources("values")))
        assertEquals("No network matches this receiver",
            "没有匹配本车的有效网络".localizedStatus(resources("values")))
    }

    @Test fun wifiStagesShowDifferentErrorsAndDoNotInferRejectionFromOnUnavailable() {
        val english = resources("values")
        val chinese = resources("values-b+zh+Hans")
        val authentication = SpecifierJoinFailure.describe(1_500, 30_000, true, true, "authentication")
        val address = SpecifierJoinFailure.describe(30_000, 30_000, true, true, "ip_provisioning")
        assertEquals("Android reported that receiver hotspot authentication failed",
            authentication.localizedStatus(english))
        assertEquals("Android 报告未能为车机热点分配 IP 地址", address.localizedStatus(chinese))
        assertEquals("The receiver hotspot has no usable local IP address yet",
            CarWifiFailure.NO_USABLE_ADDRESS.message.localizedStatus(english))
        assertEquals("Android encountered an error while binding HyperCar to the receiver network",
            CarWifiFailure.BIND_EXCEPTION.message.localizedStatus(english))
        val withoutFrameworkReason = SpecifierJoinFailure.describe(1_500, 30_000, true, true)
        assertEquals(withoutFrameworkReason, SpecifierJoinFailure.describe(1_500, 30_000, true, true, "unknown"))
        assertTrue(withoutFrameworkReason.localizedStatus(english).contains("onUnavailable=true"))
        for (failure in CarWifiFailure.entries) {
            assertEquals(failure.message, failure.message.localizedStatus(chinese))
            assertTrue(failure.message.localizedStatus(english) != failure.message)
        }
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

    @Test fun waitingForANewInvitationKeepsTheLocalizedNetworkFailure() {
        for (failure in listOf(CarWifiFailure.NO_USABLE_ADDRESS, CarWifiFailure.NO_INVITATION_ROUTE,
            CarWifiFailure.BIND_REFUSED, CarWifiFailure.BIND_EXCEPTION)) {
            val status = "等待车机新邀请：${failure.message}"
            val english = resources("values")
            assertEquals("Waiting for a new receiver invitation · ${failure.message.localizedStatus(english)}",
                status.localizedStatus(english))
            assertEquals(status, status.localizedStatus(resources("values-b+zh+Hans")))
            assertEquals("Wi-Fi reconnection timed out waiting for a receiver invitation · ${failure.message.localizedStatus(english)}",
                "同车 Wi-Fi 恢复等待邀请超时：${failure.message}".localizedStatus(english))
        }
    }

    @Test fun detachedDirectedRequestPreservesCurrentFrameworkEvidence() {
        assertEquals(CarWifiFailure.AUTHENTICATION_FAILED.message,
            SpecifierJoinFailure.describeDirected("authentication", hintSuperseded = false, hintExpired = true))
        assertEquals(CarWifiFailure.USER_REJECTED.message,
            SpecifierJoinFailure.describeDirected("user_reject", hintSuperseded = false, hintExpired = false))
        assertEquals("定向入网未获系统网络",
            SpecifierJoinFailure.describeDirected(null, hintSuperseded = false, hintExpired = false))
        assertEquals("现场热点信道已更新",
            SpecifierJoinFailure.describeDirected("authentication", hintSuperseded = true, hintExpired = false))
    }

    @Test fun nestedArbitraryFailureTextHasBoundedParsingDepth() {
        val prefix = "投屏中断："
        val detail = prefix.repeat(10_000) + "unexpected detail"
        assertEquals("Projection interrupted: ".repeat(3) + detail.removePrefix(prefix.repeat(3)),
            detail.localizedStatus(resources("values")))
    }
}
