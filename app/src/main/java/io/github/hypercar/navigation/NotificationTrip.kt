package io.github.hypercar.navigation

internal object NotificationTrip {
    private data class Trip(val meters: Long, val seconds: Long)

    private val amount = AmapNotificationParser.DISTANCE
    private val amap = Regex(
        """^(?:全程)?剩余\s*$amount\s*[，,、]\s*预计(?:还需)?\s*(?:(?<hours>\d{1,2})\s*小时\s*)?(?:(?<minutes>\d{1,3})\s*分钟)?\s*(?:到达)?[。]?$""",
    )
    private val baidu = Regex(
        """^(?:剩余\s*)?$amount\s*[，,、·\s]\s*(?:预计(?:还需)?\s*)?(?:(?<hours>\d{1,2})\s*小时\s*)?(?:(?<minutes>\d{1,3})\s*分钟?)?\s*(?:到达)?[。]?$""",
    )
    private val google = Regex(
        """^(?:(?<hours>\d{1,2})\s*(?:h|hr|hrs|hours?)\s*)?(?:(?<minutes>\d{1,3})\s*(?:min|mins|minutes?))?\s*[·•]\s*$amount\s*[·•]\s*(?:Arrive\s+)?(?:[01]?\d|2[0-3]):[0-5]\d(?:\s*[AP]M)?$""",
        RegexOption.IGNORE_CASE,
    )

    fun amap(cue: NavigationCue, texts: List<String>, posted: Long) = apply(cue, texts, posted, amap)
    fun baidu(cue: NavigationCue, texts: List<String>, posted: Long) =
        apply(cue, texts, posted, baidu).takeUnless { (it.remainingTimeSeconds ?: 0) > 86_400 } ?: cue
    fun google(cue: NavigationCue, texts: List<String>, posted: Long) = apply(cue, texts, posted, google)

    private fun apply(cue: NavigationCue, texts: List<String>, posted: Long, pattern: Regex): NavigationCue {
        val segment = cue.distanceMeters ?: return cue
        if (cue.state != 1 || posted <= 0) return cue
        val lines = texts.flatMap { it.lineSequence().map(String::trim).filter { line -> line.length in 1..128 }.toList() }
        val trip = lines.mapNotNull { pattern.matchEntire(it) }.mapNotNull { match ->
            val meters = AmapNotificationParser.distanceMeters(match) ?: return@mapNotNull null
            val hours = match.groups["hours"]?.value?.toLong() ?: 0
            val minutes = match.groups["minutes"]?.value?.toLong() ?: 0
            val seconds = hours * 3600 + minutes * 60
            Trip(meters, seconds)
        }.distinct().singleOrNull() ?: return cue
        if (trip.meters < segment || trip.seconds <= 0 || posted > Long.MAX_VALUE - trip.seconds) return cue
        return cue.copy(remainingDistanceMeters = trip.meters, remainingTimeSeconds = trip.seconds,
            estimatedArrivalEpochSeconds = posted + trip.seconds)
    }
}

internal object GoogleNotificationParser {
    private val distanceOnly = Regex(AmapNotificationParser.DISTANCE, RegexOption.IGNORE_CASE)
    private val separator = Regex("""\s*[·•]\s*""")

    fun parse(texts: List<String>, posted: Long): NavigationCue? {
        val lines = texts.flatMap { it.lineSequence().map(String::trim).filter { line -> line.length in 1..128 }.toList() }
        val segment = lines.filter(distanceOnly::matches).distinct().singleOrNull()
        val normalized = lines.map { line ->
            val parts = line.split(separator)
            val instruction = when {
                parts.size == 2 && distanceOnly.matches(parts.first()) -> parts.joinToString(" ")
                else -> line
            }
            if (segment != null && AmapNotificationParser.parse(listOf(instruction), true) == null) {
                val withDistance = "$segment $instruction"
                if (AmapNotificationParser.parse(listOf(withDistance), true) != null) withDistance else instruction
            } else instruction
        }
        val cues = normalized.mapNotNull { AmapNotificationParser.parse(listOf(it), true) }.distinct()
        val cue = cues.filter { it.state != 1 }.singleOrNull()
            ?: cues.singleOrNull() ?: return null
        // Evaluate restrictions with the full notification after checking that
        // independently parsed fields do not disagree about the turn.
        if (AmapNotificationParser.parse(normalized, true) != cue) return null
        return NotificationTrip.google(cue.copy(sourceName = "Google Maps"), lines, posted)
    }
}
