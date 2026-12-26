package io.github.hypercar.carui

private val displayHeader = Regex("""Display: mDisplayId=(\d+)\b""")
private const val MAP_WINDOW = """Window\{([0-9a-fA-F]+) u(\d+) com\.autonavi\.minimap/com\.autonavi\.map\.activity\.UcarMapActivity\}"""
private val mapFocus = Regex("""\bmCurrentFocus=$MAP_WINDOW""")
private val autoFocus = Regex("""\bmCurrentFocus=Window\{([0-9a-fA-F]+) u(\d+) com\.autonavi\.amapauto/com\.autonavi\.amapauto\.MainMapActivity\}""")
private val baiduFocus = Regex("""\bmCurrentFocus=Window\{([0-9a-fA-F]+) u(\d+) com\.baidu\.BaiduMap/${Regex.escape(MapProvider.BAIDU_MAP_ACTIVITY)}\}""")

internal fun instrumentMapProvider(displayName: String) = when (displayName) {
    "hypercar-map-amap" -> MapProvider.AMAP
    "hypercar-map-amap_auto" -> MapProvider.AMAP_AUTO
    "hypercar-map-baidu" -> MapProvider.BAIDU
    else -> null
}
private val windowHeader = Regex("""^\s*Window #\d+ Window\{""")
private val mapWindowHeader = Regex("""^\s*Window #\d+ $MAP_WINDOW:""")
private val windowDisplay = Regex("""^\s*mDisplayId=(\d+)\b""")
private val imeVisibility = Regex("""\btype=ime\b.*?\bvisible=(true|false)\b""")

internal data class InstrumentMapWindow(val token: String, val userId: Int)

/** Xiaomi can join the end of one display and the next display header on one line. */
internal fun forDisplayLines(lines: Sequence<String>, displayId: Int, visit: (String) -> Unit): Boolean {
    var display: Int? = null
    for (line in lines) {
        if ("DUMP TIMEOUT" in line) return false
        val header = displayHeader.find(line)
        if (display == displayId) visit(if (header == null) line else line.substring(0, header.range.first))
        if (header != null) {
            display = header.groupValues[1].toIntOrNull()
            if (display == displayId) visit(line.substring(header.range.last + 1))
        }
    }
    return true
}

internal fun instrumentMapWindow(lines: Sequence<String>, displayId: Int,
    provider: MapProvider = MapProvider.AMAP, visibleMap: (() -> InstrumentMapWindow?)? = null): InstrumentMapWindow? {
    if (displayId <= 0) return null
    val focus = when (provider) {
        MapProvider.AMAP -> mapFocus
        MapProvider.AMAP_AUTO -> autoFocus
        MapProvider.BAIDU -> baiduFocus
        else -> return null
    }
    val current = instrumentMapFocus(lines, displayId) ?: return null
    val map = focus.find(current)?.let { match ->
        match.groupValues[2].toIntOrNull()?.let { InstrumentMapWindow(match.groupValues[1], it) }
    }
    return map ?: if (provider == MapProvider.AMAP) visibleMap?.invoke() else null
}

/** Null means an unsafe or incomplete display dump. "mCurrentFocus=null" means
 * the display explicitly has no input focus, which is normal for a map card. */
internal fun instrumentMapFocus(lines: Sequence<String>, displayId: Int): String? {
    if (displayId <= 0) return null
    var focus = ""
    var hidden = false
    var visible = false
    val complete = forDisplayLines(lines, displayId) { line ->
        if (line.contains("mCurrentFocus=")) focus = line.trim()
        if (line.trim() == "mImeWindow=null") hidden = true
        when (imeVisibility.find(line)?.groupValues?.get(1)) {
            "true" -> visible = true
            "false" -> hidden = true
        }
    }
    return focus.takeIf { complete && hidden && !visible }
}

/** A CarWith map can keep drawing on its virtual display while the launcher owns input focus. */
internal fun visibleInstrumentMapWindow(lines: List<String>, displayId: Int): InstrumentMapWindow? =
    visibleInstrumentMapWindows(lines, setOf(displayId)).singleOrNull()?.second

internal fun visibleMapSurface(fields: List<String>): Boolean =
    fields.any { it.trim().substringBefore(" mWindowRemovalAllowed=") == "mHasSurface=true isReadyForDisplay()=true" } &&
        fields.any { it.trim() == "isVisible=true" } && fields.any { it.trim() == "isOnScreen=true" } &&
        fields.none { "mObscured=true" in it }

/** Count windows across all candidate displays before resolving ambiguity. */
internal fun visibleInstrumentMapWindows(lines: List<String>, displayIds: Set<Int>): List<Pair<Int, InstrumentMapWindow>> {
    if (lines.any { "DUMP TIMEOUT" in it }) return emptyList()
    val headers = lines.indices.filter { windowHeader.containsMatchIn(lines[it]) }
    return headers.mapIndexedNotNull { index, start ->
        val match = mapWindowHeader.find(lines[start]) ?: return@mapIndexedNotNull null
        val fields = lines.subList(start + 1, headers.getOrElse(index + 1) { lines.size })
        val displayId = fields.firstNotNullOfOrNull { windowDisplay.find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: return@mapIndexedNotNull null
        if (displayId <= 0 || displayId !in displayIds) return@mapIndexedNotNull null
        if (!visibleMapSurface(fields)) return@mapIndexedNotNull null
        val userId = match.groupValues[2].toIntOrNull() ?: return@mapIndexedNotNull null
        displayId to InstrumentMapWindow(match.groupValues[1], userId)
    }
}

/** The reader must use the requested UID as a compositor layer filter. */
internal fun <T, R> readInstrumentMap(
    uid: Int, userId: Int, window: () -> InstrumentMapWindow?, captureUid: (Int) -> T?,
    publish: (T) -> R?, release: (T) -> Unit,
): R? {
    val before = window() ?: return null
    if (uid < 0 || before.userId != userId) return null
    val frame = captureUid(uid) ?: return null
    return try { if (window() == before) publish(frame) else null } finally { release(frame) }
}
