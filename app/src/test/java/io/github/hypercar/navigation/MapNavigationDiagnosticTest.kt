package io.github.hypercar.navigation

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MapNavigationDiagnosticTest {
    @Test fun envelopeNeverIncludesDynamicKeysRoadNamesOrRouteValues() {
        val data = JSONObject().put("private-route", JSONObject().put("nextRouteName", "private-road"))
        val callback = JSONObject().put("bizType", 113).put("datas", data.toString()).put("private-field", data)
        assertEquals("navigation=true hasData=true", MapNavigationDiagnostic.envelope(callback))
        assertEquals("navigation=false hasData=false",
            MapNavigationDiagnostic.envelope(JSONObject().put("bizType", "private-route")))
    }

    @Test fun routeErrorsAndSceneModesAreLoggedWithoutRouteIdentity() {
        val result=MapNavigationDiagnostic.event(3,JSONObject("""{"errorCode":12,"status":0,"pathID":"private-route","latitude":31.123,"curRouteName":"private-road"}"""))!!
        assertTrue(result.contains("errorCode=12 status=0"))
        assertFalse(result.contains("private"))
        assertFalse(result.contains("31.123"))
        assertEquals("type=18 modeType=2; business state, rendering unknown",MapNavigationDiagnostic.event(18,JSONObject("""{"modeType":2}""")))
    }
    @Test fun opaqueOrMalformedValuesCannotLeakIntoLogs() {
        assertNull(MapNavigationDiagnostic.event(3,JSONObject("""{"errorCode":"secret","status":1.5}""")))
        assertNull(MapNavigationDiagnostic.event(27,JSONObject("""{"status":1}""")))
        assertNull(MapNavigationDiagnostic.event(7,null))
    }
}
