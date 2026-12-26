package io.github.hypercar.spike

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.IBinder

internal data class CallVolumeReduction(val device: Int, val original: Int, val minimum: Int) {
    init {
        require(device == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE || device == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        require(minimum in 0..254 && original in (minimum + 1)..255)
    }

    fun restoreIfNeeded(readIndex: (Int) -> Int, writeDeviceIndex: (Int, Int) -> Unit) {
        if (readIndex(device) == minimum) writeDeviceIndex(device, original)
    }
}

/** Use stream volume only while the recorded handset still owns the call route. */
internal class HandsetCallVolume(
    private val activeDevice: () -> Int?,
    private val streamIndex: () -> Int,
    private val setStreamIndex: (Int) -> Unit,
    private val deviceIndex: (Int) -> Int,
    private val setDeviceIndex: (Int, Int) -> Unit,
) {
    fun reduction(device: Int, minimum: Int): CallVolumeReduction? {
        val original = streamIndex()
        if (original <= minimum) return null
        // Hangup can change the route before restoration. Make sure the pinned device is
        // readable and its APIs available before committing a new stream reduction.
        if (runCatching { deviceIndex(device) }.getOrNull() != original) return null
        return CallVolumeReduction(device, original, minimum)
    }

    fun reduce(change: CallVolumeReduction, current: () -> Boolean) {
        setStreamIndex(change.minimum)
        // Both reads can block across hangup. Retry only an ignored write on the same call.
        if (activeDevice() == change.device && streamIndex() == change.original &&
            activeDevice() == change.device && current()) {
            setDeviceIndex(change.device, change.minimum)
        }
    }

    fun reduced(change: CallVolumeReduction): Boolean {
        if (activeDevice() == change.device) {
            val index = streamIndex()
            if (activeDevice() == change.device) return index == change.minimum
        }
        // Propagate read failures. The watchdog must retain the journal for another read.
        return deviceIndex(change.device) == change.minimum
    }

    fun restore(change: CallVolumeReduction, current: () -> Boolean) {
        if (activeDevice() == change.device) {
            val index = streamIndex()
            if (activeDevice() == change.device) {
                check(current())
                if (index != change.minimum) return // A manual adjustment wins.
                setStreamIndex(change.original)
                if (activeDevice() == change.device && streamIndex() != change.minimum) return
            }
        }
        change.restoreIfNeeded(deviceIndex) { device, index ->
            check(current())
            setDeviceIndex(device, index)
        }
    }
}

/** The optional SystemApi is only required for a device-pinned read or write. */
internal class DeviceCallVolume {
    // The shell has MODIFY_AUDIO_ROUTING. These device-volume APIs are SystemApi.
    private val deviceClass = Class.forName("android.media.AudioDeviceAttributes")
    private val volumeClass = Class.forName("android.media.VolumeInfo")
    private val builderClass = Class.forName("android.media.VolumeInfo\$Builder")
    // AudioDeviceVolumeManager requires a non-null application context. The shell
    // service uses the same permission-checked AudioService methods directly.
    private val serviceClass = Class.forName("android.media.IAudioService")
    private val service = Class.forName("android.media.IAudioService\$Stub")
        .getMethod("asInterface", IBinder::class.java)
        .invoke(null, Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, Context.AUDIO_SERVICE))
    private val getVolume = serviceClass.getMethod("getDeviceVolume", volumeClass, deviceClass, String::class.java)
    private val setVolume = serviceClass.getMethod("setDeviceVolume", volumeClass, deviceClass, String::class.java)

    private fun device(type: Int) = deviceClass.getConstructor(Int::class.javaPrimitiveType,
        Int::class.javaPrimitiveType, String::class.java).newInstance(2, type, "")

    private fun volume(index: Int? = null): Any {
        val builder = builderClass.getConstructor(Int::class.javaPrimitiveType)
            .newInstance(AudioManager.STREAM_VOICE_CALL)
        if (index != null) builderClass.getMethod("setVolumeIndex", Int::class.javaPrimitiveType).invoke(builder, index)
        return builderClass.getMethod("build").invoke(builder)
    }

    fun index(device: Int): Int {
        val result = getVolume.invoke(service, volume(), device(device), "com.android.shell")
        return (volumeClass.getMethod("getVolumeIndex").invoke(result) as Int).also { check(it in 0..255) }
    }

    fun setIndex(device: Int, target: Int) {
        setVolume.invoke(service, volume(target), device(device), "com.android.shell")
    }

}
