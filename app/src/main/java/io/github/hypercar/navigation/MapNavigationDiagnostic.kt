package io.github.hypercar.navigation

import org.json.JSONObject

/** Numeric business state only: no route IDs, road names, coordinates or opaque payloads. */
internal object MapNavigationDiagnostic {
    // A callback can contain arbitrary nested keys (including path IDs). Never
    // enumerate or serialize them, even when verbose diagnostics are enabled.
    fun envelope(json: JSONObject): String {
        val business = (json.opt("bizType") as? Number)?.toDouble()
        return "navigation=${business == 113.0} hasData=${json.has("datas") || json.has("data")}"
    }

    fun event(type: Int, data: JSONObject?): String? {
        val fields = when (type) {
            3 -> listOf("eventType", "errorCode", "routeType", "status", "operationType")
            7 -> listOf("naviMode", "naviType")
            18 -> listOf("modeType")
            else -> return null
        }
        val values = fields.mapNotNull { field ->
            val value = data?.opt(field) as? Number ?: return@mapNotNull null
            val number = value.toDouble()
            if (!number.isFinite() || number != value.toLong().toDouble()) null else "$field=${value.toLong()}"
        }
        return if (values.isEmpty()) null else "type=$type ${values.joinToString(" ")}; business state, rendering unknown"
    }
}
