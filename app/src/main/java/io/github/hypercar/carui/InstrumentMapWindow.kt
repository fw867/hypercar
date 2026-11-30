package io.github.hypercar.carui

private val displayHeader = Regex("""Display: mDisplayId=(\d+)\b""")
private const val MAP_WINDOW = """Window\{([0-9a-fA-F]+) u(\d+) com\.autonavi\.minimap/com\.autonavi\.map\.activity\.UcarMapActivity\}"""
private val mapFocus = Regex("""\bmCurrentFocus=$MAP_WINDOW""")
private val windowHeader = Regex("""^\s*Window #\d+ Window\{""")
private val mapWindowHeader = Regex("""^\s*Window #\d+ $MAP_WINDOW:""")
private val windowDisplay = Regex("""^\s*mDisplayId=(\d+)\b""")
private val imeVisibility = Regex("""\btype=ime\b.*?\bvisible=(true|false)\b""")

internal data class InstrumentMapWindow(val token: String, val userId: Int)

internal fun instrumentMapWindow(lines: Sequence<String>, displayId: Int,
    visibleMap: (() -> InstrumentMapWindow?)? = null): InstrumentMapWindow? {
    var display: Int? = null
    var map: InstrumentMapWindow? = null
    var hidden = false
    var visible = false
    fun fields(line: String) {
        if (display == displayId) {
            if (line.contains("mCurrentFocus=")) map = mapFocus.find(line)?.let { match ->
                match.groupValues[2].toIntOrNull()?.let { InstrumentMapWindow(match.groupValues[1], it) }
            }
            if (line.trim() == "mImeWindow=null") hidden = true
            when (imeVisibility.find(line)?.groupValues?.get(1)) {
                "true" -> visible = true
                "false" -> hidden = true
            }
        }
    }
    for (line in lines) {
        if ("DUMP TIMEOUT" in line) return null
        val header = displayHeader.find(line)
        if (header == null) fields(line) else {
            // Xiaomi joins the previous display's last mImeWindow and the next header on one line.
            fields(line.substring(0, header.range.first))
            display = header.groupValues[1].toIntOrNull()
            fields(line.substring(header.range.last + 1))
        }
    }
    if (!hidden || visible) return null
    return map ?: visibleMap?.invoke()
}

/** A CarWith map can keep drawing on its virtual display while the launcher owns input focus. */
internal fun visibleInstrumentMapWindow(lines: List<String>, displayId: Int): InstrumentMapWindow? {
    if (displayId <= 0 || lines.any { "DUMP TIMEOUT" in it }) return null
    val headers = lines.indices.filter { windowHeader.containsMatchIn(lines[it]) }
    return headers.mapIndexedNotNull { index, start ->
        val match = mapWindowHeader.find(lines[start]) ?: return@mapIndexedNotNull null
        val fields = lines.subList(start + 1, headers.getOrElse(index + 1) { lines.size })
        val onDisplay = fields.any { windowDisplay.find(it)?.groupValues?.get(1)?.toIntOrNull() == displayId }
        val surfaceReady = fields.any { it.trim().substringBefore(" mWindowRemovalAllowed=") == "mHasSurface=true isReadyForDisplay()=true" }
        val visible = fields.any { it.trim() == "isVisible=true" } && fields.any { it.trim() == "isOnScreen=true" }
        if (!onDisplay || !surfaceReady || !visible || fields.any { "mObscured=true" in it }) return@mapIndexedNotNull null
        val userId = match.groupValues[2].toIntOrNull() ?: return@mapIndexedNotNull null
        InstrumentMapWindow(match.groupValues[1], userId)
    }.singleOrNull()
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
