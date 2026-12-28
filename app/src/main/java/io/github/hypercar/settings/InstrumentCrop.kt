package io.github.hypercar.settings

/** Horizontal correction in half percentage points of the source window. */
internal enum class InstrumentCrop(val key: String) {
    Card("cluster_card_x"),
    Full("cluster_full_x");

    companion object {
        // Keep the widest Baidu card inside the existing composition zoom limit.
        const val LIMIT = 25
        fun select(full: Boolean) = if (full) Full else Card

        // System launchers do not label their displays. Compare aspect ratios
        // rather than raw pixels, since the projected canvas can be scaled.
        fun projected(width: Int, height: Int, viewWidth: Int, viewHeight: Int): InstrumentCrop {
            if (width <= 0 || height <= 0 || viewWidth <= 0 || viewHeight <= 0) return Full
            return select(width * viewHeight.toLong() * 100 >= height * viewWidth.toLong() * 85)
        }
    }
}
