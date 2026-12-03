package com.example.playback

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.os.Build
import com.example.core.ffi.RustCoreBridge

data class AudioOutputDeviceItem(
    val id: Int,
    val name: String,
    val typeLabel: String,
    val isWiredOrBluetooth: Boolean,
    val isSelected: Boolean = false,
)

/**
 * Inspects Android audio hardware capabilities across API 28+ devices.
 * Bit-perfect USB mixer attributes require Android 14 (API 34+); Android 9-13
 * cleanly reports AAudio shared/exclusive capability and marks resampled output honestly.
 */
object AudioOutputCapabilities {

    fun inspect(context: Context): AudioOutputCapabilitiesSnapshot {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val pm = context.packageManager

        val sampleRate = audioManager
            ?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
            ?: 48_000

        val framesPerBuffer = audioManager
            ?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            ?.toIntOrNull()
            ?.takeIf { it > 0 }
            ?: 256

        val hasLowLatency = pm.hasSystemFeature(PackageManager.FEATURE_AUDIO_LOW_LATENCY)
        val hasProAudio = pm.hasSystemFeature(PackageManager.FEATURE_AUDIO_PRO)

        val usbDevice = findConnectedUsbOutputDevice(audioManager)
        val bluetoothActive = isBluetoothOutputActive(audioManager)
        val bitPerfectUsbSupported = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            audioManager != null &&
            usbDevice != null &&
            !bluetoothActive
        ) {
            supportsBitPerfectUsbMixer(audioManager, usbDevice)
        } else {
            false
        }

        return AudioOutputCapabilitiesSnapshot(
            apiLevel = Build.VERSION.SDK_INT,
            hardwareSampleRateHz = sampleRate,
            framesPerBuffer = framesPerBuffer,
            hasLowLatencyFeature = hasLowLatency,
            hasProAudioFeature = hasProAudio,
            usbDacConnected = usbDevice != null,
            usbBitPerfectSupported = bitPerfectUsbSupported,
            usbDeviceName = usbDevice?.productName?.toString(),
            rustLibraryBundled = RustCoreBridge.isNativeLibraryLoaded(),
            isBluetoothOutputActive = bluetoothActive,
        )
    }

    fun isBluetoothOutputActive(audioManager: AudioManager?): Boolean {
        if (audioManager == null) return false
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val hasBt = outputs.any { isBluetoothDeviceType(it.type) }
        val hasUsb = outputs.any {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
        }
        return hasBt && !hasUsb
    }

    fun isBluetoothDeviceType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLE_SPEAKER

    fun findConnectedUsbOutputDevice(audioManager: AudioManager?): AudioDeviceInfo? {
        if (audioManager == null) return null
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { device ->
            device.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                device.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                device.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun supportsBitPerfectUsbMixer(
        audioManager: AudioManager,
        usbDevice: AudioDeviceInfo,
    ): Boolean {
        return runCatching {
            audioManager.getSupportedMixerAttributes(usbDevice).any { attr ->
                attr.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
            }
        }.getOrDefault(false)
    }

    /**
     * Requests Android 14+ bit-perfect USB mixer attributes matching the decoded stream format.
     * Returns true only if the system granted BIT_PERFECT mixer attributes.
     */
    fun tryApplyBitPerfectUsbMixer(
        context: Context,
        sampleRateHz: Int,
        bitsPerSample: Int,
    ): Pair<Boolean, AudioDeviceInfo?> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return false to null
        }
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return false to null
        if (isBluetoothOutputActive(audioManager)) {
            return false to null
        }
        val usbDevice = findConnectedUsbOutputDevice(audioManager) ?: return false to null

        val targetEncoding = when (bitsPerSample) {
            24 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
            32 -> AudioFormat.ENCODING_PCM_32BIT
            else -> AudioFormat.ENCODING_PCM_16BIT
        }

        return runCatching {
            val supported = audioManager.getSupportedMixerAttributes(usbDevice)
            val chosen = supported.firstOrNull { attr ->
                attr.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
                    attr.format.sampleRate == sampleRateHz &&
                    attr.format.encoding == targetEncoding
            } ?: supported.firstOrNull { attr ->
                attr.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
                    attr.format.sampleRate == sampleRateHz
            } ?: return@runCatching false to usbDevice

            val mediaAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()

            val applied = audioManager.setPreferredMixerAttributes(mediaAttrs, usbDevice, chosen)
            applied to usbDevice
        }.getOrDefault(false to usbDevice)
    }

    fun clearBitPerfectUsbMixer(context: Context, usbDevice: AudioDeviceInfo?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || usbDevice == null) {
            return
        }
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            val mediaAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            audioManager.clearPreferredMixerAttributes(mediaAttrs, usbDevice)
        }
    }

    fun enumerateOutputDevices(
        context: Context,
        selectedDeviceId: Int?,
    ): List<AudioOutputDeviceItem> {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return emptyList()
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { isSelectableMediaOutputType(it.type) }
            .distinctBy { it.id }
            .map { device ->
                val rawLabel = typeLabelFor(device.type)
                val productName = device.productName?.toString()?.trim().orEmpty()
                val displayName = if (productName.isNotEmpty() && !productName.equals(rawLabel, ignoreCase = true)) {
                    productName
                } else {
                    rawLabel
                }
                AudioOutputDeviceItem(
                    id = device.id,
                    name = displayName,
                    typeLabel = rawLabel,
                    isWiredOrBluetooth = isWiredOrBluetoothAudioDevice(device),
                    isSelected = device.id == selectedDeviceId,
                )
            }
    }

    fun findOutputDeviceById(context: Context, deviceId: Int?): AudioDeviceInfo? {
        if (deviceId == null || deviceId <= 0) return null
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.id == deviceId }
    }

    fun isWiredOrBluetoothAudioDevice(device: AudioDeviceInfo): Boolean = when (device.type) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_HEARING_AID -> true
        else -> false
    }

    fun formatDeviceTypeLabel(type: Int): String = typeLabelFor(type)

    private fun isSelectableMediaOutputType(type: Int): Boolean = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_HEARING_AID -> true
        else -> false
    }

    private fun typeLabelFor(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone Speaker"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired Headphones"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth Audio"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB DAC"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Headset"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI Output"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "Line Out"
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "LE Audio"
        AudioDeviceInfo.TYPE_HEARING_AID -> "Hearing Aid"
        else -> "Audio Output"
    }
}
