package io.github.hypercar.navigation

import io.github.hypercar.R
import io.github.hypercar.core.StatusStrings
import io.github.hypercar.iap2.Iap2Csm
import io.github.hypercar.iap2.RouteGuidanceSession
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class NavigationGuidanceTextTest {
    private fun strings(folder: String): StatusStrings {
        val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
        val labels = buildMap {
            val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            for (file in res.resolve(folder).listFiles { f -> f.name in setOf("car_strings.xml", "navigation_strings.xml") }.orEmpty()) {
                val nodes = parser.parse(file).getElementsByTagName("string")
                for (i in 0 until nodes.length) {
                    val node = nodes.item(i) as Element
                    put(R.string::class.java.getField(node.getAttribute("name")).getInt(null), node.textContent)
                }
            }
        }
        return StatusStrings { id, args -> String.format(Locale.ROOT, labels.getValue(id), *args) }
    }

    @Test fun switchingLocaleChangesGeneratedTextForTheSameHudRouteAndClusterFrame() {
        val cue = CarWithCueMapper.map(2, 11, 300, "人民路")!!.copy(routeGeneration = 42,
            remainingDistanceMeters = 3500, estimatedArrivalEpochSeconds = 2_000_000)
        val session = RouteGuidanceSession {}
        session.handle(Iap2Csm.Frame(0x5200, Iap2Csm.u16(0, 1)))
        val english = strings("values")
        val chinese = strings("values-b+zh+Hans")
        for ((now, language, expected) in listOf(Triple(0L, english, "Keep left 人民路"), Triple(2000L, chinese, "靠左行驶 人民路"))) {
            val displayed = cue.withDisplayInstruction(language)
            val packet = session.updates(now, true, displayed).single { it.messageId == 0x5202 }
            val fields = Iap2Csm.parseParams(packet.body).associate { it.id to it.value }
            assertEquals(expected, fields.getValue(2).decodeToString().trimEnd('\u0000'))
            assertArrayEquals(byteArrayOf(13), fields.getValue(3))
            assertEquals(42L, displayed.routeGeneration)
        }
        assertEquals("300 m  Keep left 人民路", cue.clusterBannerText(english))
        assertEquals("300 米  靠左行驶 人民路", cue.clusterBannerText(chinese))
        val queuedSession = RouteGuidanceSession {}
        queuedSession.handle(Iap2Csm.Frame(0x5200, Iap2Csm.u16(0, 1)))
        var activeLanguage = english
        val queued = queuedSession.queuedUpdates(0, true, cue.withDisplayInstruction(activeLanguage),
            liveCue = { true to cue.withDisplayInstruction(activeLanguage) }).single { it.frame.messageId == 0x5202 }
        val mayWrite = checkNotNull(queued.liveSourceAllowsFirstWrite)
        assertTrue(mayWrite())
        activeLanguage = chinese
        assertFalse(mayWrite())
    }

    @Test fun structuredLinkManeuversAndExternalWordsStayDistinct() {
        val state = AmapLinkNavigationState()
        val token = state.begin()
        val data = JSONObject().put("curManeuverID", 20).put("segmentRemainDist", 40).put("nextRouteName", "Left Road")
        assertTrue(state.accept(token, 4, data, 1000))
        val english = strings("values")
        assertEquals("Continue ahead Left Road", state.snapshot(1000)!!.withDisplayInstruction(english).instruction)
        assertTrue(state.accept(token, 5, JSONObject().put("maneuverID", 2), 1100))
        assertEquals("Turn left", state.snapshot(1100)!!.withDisplayInstruction(english).instruction)
        val published = AmapNotificationParser.parse(listOf("35米后右转进入Turn Left Road"), true)!!
        assertEquals("35 m  右转进入Turn Left Road", published.clusterBannerText(english))
        assertEquals(published, published.withDisplayInstruction(english))
    }
}
