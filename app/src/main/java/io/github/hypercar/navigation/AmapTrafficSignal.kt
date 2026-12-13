package io.github.hypercar.navigation

import io.github.hypercar.R
import io.github.hypercar.core.StatusStrings
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos

/** A type 12 can contain several lights, including through lights before the turn.
 * Match the actual position against type 2 link endpoints. remainDis is not the
 * distance from the car to the light in the captured Link data.
 */
internal object AmapTrafficSignal {
    const val MAX_AGE_MS = 2_000L
    private const val RANGE_METERS = 120L

    data class End(val lon: Double, val lat: Double, val metersToTurn: Long)
    data class Reading(val color: Int, val seconds: Int, val at: Long, val metersToTurn: Long) {
        fun fresh(now: Long) = now - at in 0 until minOf(MAX_AGE_MS, seconds * 1_000L)

        fun display(now: Long, distance: Long?, strings: StatusStrings?): HudSignal? {
            if (!fresh(now) || distance == null || distance - metersToTurn !in 0..RANGE_METERS) return null
            val left = seconds - ((now - at) / 1000).toInt()
            val name = when (color) {
                R.string.hud_signal_red -> "红灯"
                R.string.hud_signal_green -> "绿灯"
                else -> "黄灯"
            }
            val text = strings?.getString(color, left) ?: "$name${left}秒"
            val label = if (metersToTurn > 0) strings?.getString(R.string.hud_signal_straight, text) ?: "直行$text" else text
            return HudSignal(label, at, color)
        }
    }

    private fun number(value: Any?) = (value as? Number)?.toDouble()?.takeIf { it.isFinite() }
    private fun int(value: Any?) = number(value)?.let { v -> v.toInt().takeIf { it.toDouble() == v } }

    fun endpoints(segment: JSONObject, length: Long): List<End> {
        val links = segment.optJSONArray("linkInfo") ?: return emptyList()
        if (links.length() !in 1..4096) return emptyList()
        var tail = length
        val ends = ArrayList<End>(links.length())
        for (i in 0 until links.length()) {
            val link = links.optJSONObject(i) ?: return emptyList()
            tail -= int(link.opt("length"))?.takeIf { it > 0 } ?: return emptyList()
            val xs = link.optJSONArray("lon") ?: return emptyList()
            val ys = link.optJSONArray("lat") ?: return emptyList()
            if (xs.length() != ys.length()) return emptyList()
            val x = number(xs.opt(xs.length() - 1))?.takeIf { abs(it) <= 180 } ?: return emptyList()
            val y = number(ys.opt(ys.length() - 1))?.takeIf { abs(it) <= 90 } ?: return emptyList()
            ends.add(End(x, y, tail))
        }
        return if (tail == 0L) ends else emptyList()
    }

    fun read(info: JSONObject?, ends: List<End>, distance: Long, turn: Int?, at: Long): Reading? {
        val lights = info?.optJSONArray("commonInfos") ?: return null
        if (lights.length() !in 1..32 || ends.isEmpty()) return null
        var selected: JSONObject? = null
        var nearest = -1L
        var ambiguous = false
        for (index in 0 until lights.length()) {
            val light = lights.optJSONObject(index) ?: return null
            val pos = light.optJSONObject("pos") ?: return null
            val x = number(pos.opt("lon"))?.takeIf { abs(it) <= 180 } ?: return null
            val y = number(pos.opt("lat"))?.takeIf { abs(it) <= 90 } ?: return null
            val scale = 111_320 * cos(Math.toRadians(y))
            val matches = ends.filter {
                val dx = (it.lon - x) * scale
                val dy = (it.lat - y) * 111_320
                dx * dx + dy * dy <= 25.0
            }
            if (matches.size > 1) return null
            val tail = matches.firstOrNull()?.metersToTurn ?: continue
            if (distance - tail !in 0..RANGE_METERS || tail < nearest) continue
            ambiguous = tail == nearest
            selected = light
            nearest = tail
        }
        if (ambiguous) return null
        // Do not skip a nearer light with an unknown phase in favour of a later one.
        val states = selected?.optJSONArray("statusInfos") ?: return null
        if (states.length() !in 1..16) return null
        val direction = if (nearest > 0L) 8 else when (turn) {
            NavigationTurn.LEFT.wireType -> 1
            NavigationTurn.RIGHT.wireType -> 2
            NavigationTurn.STRAIGHT.wireType -> 8
            else -> return null
        }
        var reading: Reading? = null
        for (index in 0 until states.length()) {
            val state = states.optJSONObject(index) ?: return null
            if (int(state.opt("mainAction")) != direction) continue
            if (reading != null || int(state.opt("showType")) != 2) return null
            val color = when (int(state.opt("status"))) {
                2, 3 -> R.string.hud_signal_red
                4, 5 -> R.string.hud_signal_green
                8 -> R.string.hud_signal_yellow
                else -> return null
            }
            val seconds = int(state.opt("remainTime"))?.takeIf { it in 1..300 } ?: return null
            reading = Reading(color, seconds, at, nearest)
        }
        return reading
    }
}
