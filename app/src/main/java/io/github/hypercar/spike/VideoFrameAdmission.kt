package io.github.hypercar.spike

/** Capture the binding before reading a codec buffer. Mutations run under the caster lock. */
internal class VideoFrameAdmission(engineToken: Long) {
    class Binding(val engineToken: Long, val earliestPresentationUs: Long = Long.MIN_VALUE)

    @Volatile var binding = Binding(engineToken)
        private set
    private var awaitingKeyFrame = true
    private var replacementSyncRequested = false

    fun requireKeyFrame(engineToken: Long = binding.engineToken,
                        earliestPresentationUs: Long = binding.earliestPresentationUs) {
        binding = Binding(engineToken, earliestPresentationUs)
        awaitingKeyFrame = true
        replacementSyncRequested = false
    }

    fun admit(captured: Binding, keyFrame: Boolean, presentationTimeUs: Long): Boolean {
        if (captured !== binding || presentationTimeUs < captured.earliestPresentationUs ||
            (awaitingKeyFrame && !keyFrame)) return false
        awaitingKeyFrame = false
        return true
    }

    fun takeReplacementSync(captured: Binding, keyFrame: Boolean, presentationTimeUs: Long): Boolean {
        if (captured !== binding || !awaitingKeyFrame || replacementSyncRequested ||
            !keyFrame || presentationTimeUs >= captured.earliestPresentationUs) return false
        replacementSyncRequested = true
        return true
    }
}
