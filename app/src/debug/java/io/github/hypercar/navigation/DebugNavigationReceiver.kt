package io.github.hypercar.navigation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import io.github.hypercar.core.StatusStrings
import io.github.hypercar.session.HyperCarRepo
import org.json.JSONObject

/** Explicit shell broadcast only. No caller-supplied route data or protocol packets. */
class DebugNavigationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getStringExtra("step")) {
            "off" -> HudSourceWrites.publish {
                NavigationSources.preview.set(null)
                resultData = "off"
            }
            "demo" -> {
                if (!HyperCarRepo.hudNavigationAllowed || NavigationSources.ownedRouteGeneration() != null) {
                    resultData = "HUD disabled or real route active"
                    return
                }
                val strings = StatusStrings(context.resources::getString)
                HudSourceWrites.publish {
                    if (HyperCarRepo.hudNavigationAllowed) {
                        NavigationSources.preview.set(DebugHudDrive(SystemClock.elapsedRealtime(), strings)::sample)
                        resultData = "demo"
                    }
                }
            }
        }
    }
}

/** An isolated Link binding advanced by the usual HUD poll. No background task or map injection. */
internal class DebugHudDrive(private val start: Long, strings: StatusStrings? = null) {
    private val link = AmapLinkNavigationState(strings)
    private val token = link.begin()
    private val empty = ClusterRouteObservation(null, null, null)
    private var lastTick = -1
    private var current: NavigationCue? = null

    @Synchronized fun sample(now: Long): NavigationCue? {
        val age = now - start
        if (age !in 0 until 30_000L) return null
        val tick = (age / 1000).toInt()
        if (tick <= lastTick) return current
        if (lastTick < 0) link.accept(token, 2, JSONObject("""{"highlightRoute":101,"info":{"101":{"segmentInfo":[
            {"length":300,"iconType":2,"linkInfo":[{"lon":[120,120.003],"lat":[30,30],"length":300}]},
            {"length":500,"iconType":3,"linkInfo":[{"lon":[120.003,120.008],"lat":[30,30],"length":500}]}
        ]}}}"""), now)
        lastTick = tick
        current = when (tick) {
            in 16..18 -> NavigationCue("", null, null, state = 5, routeGeneration = current?.routeGeneration)
            in 27..29 -> {
                if (current?.state != 0) link.accept(token, 100, null, now)
                link.hudSnapshot(now, empty)
            }
            else -> drive(tick, now)
        }
        return current
    }

    private fun drive(tick: Int, now: Long): NavigationCue? {
        val (segment, icon) = when (tick) {
            in 0..9 -> 0 to 2
            in 10..12 -> 1 to 3
            in 13..15 -> 2 to 9
            in 19..22 -> 0 to 11
            else -> 1 to 2
        }
        val distance = if (tick < 10) 60 - tick * 5 else 150 - tick * 4
        link.accept(token, 4, JSONObject().put("pathID", if (tick < 19) 101 else 102).put("curSegIdx", segment)
            .put("curManeuverID", icon).put("segmentRemainDist", distance).put("nextRouteName", "模拟路")
            .put("routeRemainDist", distance + if (segment == 0) 500 else 0).put("routeRemainTime", 90 - tick), now)
        if (tick < 3) link.accept(token, 14,
            JSONObject("""{"laneCount":3,"backLane":[1,0,3],"frontLane":[1,255,255]}"""), now)
        if (tick in 3..9) {
            val (status, seconds) = when (tick) {
                in 3..6 -> 2 to (7 - tick)
                7 -> 8 to 1
                else -> 4 to (10 - tick)
            }
            link.accept(token, 12, JSONObject("""{"commonInfos":[{"pos":{"lon":120.003,"lat":30},
                "statusInfos":[{"status":$status,"remainTime":$seconds,"mainAction":1,"showType":2}]}]}"""), now)
        } else link.accept(token, 13, null, now)
        return link.hudSnapshot(now, empty)
    }
}
