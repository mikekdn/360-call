package app.x6call

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * Where a call's sound comes out: the loudspeaker, the earpiece, a Bluetooth headset or wired
 * headphones. Lists what the phone has right now and switches between them.
 */
object SoundRoute {
    class Output(val id: Int, val label: String, val current: Boolean)

    private fun audio(context: Context) = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun label(device: AudioDeviceInfo): String? = when (device.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Phone earpiece"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET ->
            "Bluetooth" + (device.productName?.toString()?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET -> "Headphones"
        else -> null
    }

    fun outputs(context: Context): List<Output> {
        val audio = audio(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val now = audio.communicationDevice?.id
            return audio.availableCommunicationDevices.mapNotNull { device ->
                label(device)?.let { Output(device.id, it, device.id == now) }
            }
        }
        // Older phones only tell the loudspeaker from everything else.
        @Suppress("DEPRECATION")
        val speaker = audio.isSpeakerphoneOn
        return listOf(Output(1, "Speaker", speaker), Output(0, "Phone earpiece or headset", !speaker))
    }

    /** Sends the call's sound to the output with this [id] (one of [outputs]). */
    fun use(context: Context, id: Int): Boolean = runCatching {
        val audio = audio(context)
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val device = audio.availableCommunicationDevices.firstOrNull { it.id == id } ?: return false
            audio.setCommunicationDevice(device)
        } else {
            @Suppress("DEPRECATION")
            audio.isSpeakerphoneOn = id == 1
            true
        }
    }.getOrDefault(false)

    /** Back to the phone's own choice, when the call is over. */
    fun release(context: Context) {
        runCatching {
            val audio = audio(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) audio.clearCommunicationDevice()
            audio.mode = AudioManager.MODE_NORMAL
        }
    }
}
