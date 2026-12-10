package com.jarvis.assistant.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import androidx.core.content.ContextCompat
import com.jarvis.assistant.debug.JarvisLogStore

/**
 * Dynamically routes AudioRecord input to connected headset/earbud microphones so
 * close-talk earbud mics (3-8cm from user's mouth) are used instead of the distant phone mic.
 *
 * Priority order:
 * 1. Wired / USB headset (`TYPE_WIRED_HEADSET`, `TYPE_USB_HEADSET`) — zero impact on music playback.
 * 2. LE Audio BLE headset (`TYPE_BLE_HEADSET`, Android 13+) — high-quality duplex mic without HFP loss.
 * 3. Classic Bluetooth TWS / Neckband (`TYPE_BLUETOOTH_SCO`) — uses HFP SCO when preferred & healthy,
 *    with automatic fallback if headset SCO drops to digital zero.
 * 4. Device mic (`UNPROCESSED` when GTCRN neural denoiser is active so whispers aren't OEM-gated,
 *    falling back cleanly to `VOICE_RECOGNITION` -> `MIC`).
 */
object HeadsetMicRouter {

    enum class RouteKind {
        WIRED_OR_USB_HEADSET,
        BLE_HEADSET,
        CLASSIC_BT_SCO,
        BUILT_IN_MIC
    }

    data class MicSession(
        val audioRecord: AudioRecord,
        val routeKind: RouteKind,
        val deviceLabel: String,
        val scoActivated: Boolean,
        val usesUnprocessedSource: Boolean
    )

    @Volatile
    private var scoCooldownUntilMs = 0L

    fun reportScoFailureCooldown() {
        scoCooldownUntilMs = System.currentTimeMillis() + 45_000L
        JarvisLogStore.log("MIC_ROUTE", "Bluetooth SCO returned muted audio; cooling down 45s and using fallback mic.")
    }

    fun hasConnectedHeadsetInput(context: Context, audioManager: AudioManager): Boolean {
        return findExternalInputDevice(context, audioManager, allowSco = true) != null
    }

    @SuppressLint("MissingPermission")
    fun openBestAudioRecord(
        context: Context,
        audioManager: AudioManager,
        sampleRate: Int,
        bufferSize: Int,
        isMediaPlaying: Boolean
    ): MicSession? {
        val btEarbudMode = VoiceprintManager.getEarbudMicMode(context)
        val allowClassicSco = when (btEarbudMode) {
            VoiceprintManager.EarbudMicMode.ALWAYS_BT_SCO -> true
            VoiceprintManager.EarbudMicMode.SMART_AUTO -> !isMediaPlaying
            VoiceprintManager.EarbudMicMode.PHONE_MIC_ONLY -> false
        } && System.currentTimeMillis() >= scoCooldownUntilMs

        val allowExternalAny = btEarbudMode != VoiceprintManager.EarbudMicMode.PHONE_MIC_ONLY

        // 1. Try Wired / USB or BLE Audio headset first (works seamlessly alongside A2DP/media)
        if (allowExternalAny) {
            val nonScoHeadset = findNonScoExternalInput(context, audioManager)
            if (nonScoHeadset != null) {
                val (device, kind) = nonScoHeadset
                val prefersUnprocessed = SherpaOnnxAudioEngine.hasDenoiser() && supportsUnprocessed(audioManager)
                val sources = if (prefersUnprocessed) {
                    intArrayOf(
                        MediaRecorder.AudioSource.UNPROCESSED,
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        MediaRecorder.AudioSource.MIC
                    )
                } else {
                    intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
                }
                for (src in sources) {
                    val ar = tryBuildAudioRecord(src, sampleRate, bufferSize) ?: continue
                    val routed = trySetPreferredDevice(ar, device)
                    if (routed) {
                        val label = device.productName?.toString().orEmpty().ifBlank { kind.name }
                        return MicSession(
                            audioRecord = ar,
                            routeKind = kind,
                            deviceLabel = label,
                            scoActivated = false,
                            usesUnprocessedSource = (src == MediaRecorder.AudioSource.UNPROCESSED)
                        )
                    }
                    try { ar.release() } catch (_: Exception) {}
                }
            }
        }

        // 2. Try Classic Bluetooth Earbuds (HFP SCO) so TWS close-talk mic replaces pocket/table phone mic
        if (allowClassicSco && hasBluetoothPermission(context)) {
            val scoInput = findScoInputDevice(audioManager)
            if (scoInput != null) {
                val scoReady = tryActivateBluetoothSco(audioManager)
                if (scoReady) {
                    val scoSources = intArrayOf(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        MediaRecorder.AudioSource.MIC
                    )
                    for (src in scoSources) {
                        val ar = tryBuildAudioRecord(src, sampleRate, bufferSize) ?: continue
                        val routed = trySetPreferredDevice(ar, scoInput)
                        if (routed) {
                            val label = scoInput.productName?.toString().orEmpty().ifBlank { "Bluetooth Earbuds" }
                            return MicSession(
                                audioRecord = ar,
                                routeKind = RouteKind.CLASSIC_BT_SCO,
                                deviceLabel = label,
                                scoActivated = true,
                                usesUnprocessedSource = false
                            )
                        }
                        try { ar.release() } catch (_: Exception) {}
                    }
                    releaseBluetoothSco(audioManager)
                }
            }
        }

        // 3. Fallback: Built-in device mic (UNPROCESSED preserves whispers when GTCRN neural denoiser is loaded)
        val prefersUnprocessed = SherpaOnnxAudioEngine.hasDenoiser() && supportsUnprocessed(audioManager)
        val builtInSources = if (prefersUnprocessed) {
            intArrayOf(
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
            )
        } else {
            intArrayOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
            )
        }
        for (src in builtInSources) {
            val ar = tryBuildAudioRecord(src, sampleRate, bufferSize) ?: continue
            return MicSession(
                audioRecord = ar,
                routeKind = RouteKind.BUILT_IN_MIC,
                deviceLabel = if (src == MediaRecorder.AudioSource.UNPROCESSED) "Built-in Mic (Raw+GTCRN)" else "Built-in Mic",
                scoActivated = false,
                usesUnprocessedSource = (src == MediaRecorder.AudioSource.UNPROCESSED)
            )
        }
        return null
    }

    fun closeSession(audioManager: AudioManager, session: MicSession?) {
        if (session == null) return
        try {
            if (session.audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                session.audioRecord.stop()
            }
        } catch (_: Exception) {
        }
        try {
            session.audioRecord.release()
        } catch (_: Exception) {
        }
        if (session.scoActivated) {
            releaseBluetoothSco(audioManager)
        }
    }

    fun describeActiveRoute(context: Context, audioManager: AudioManager, isMediaPlaying: Boolean): String {
        val btMode = VoiceprintManager.getEarbudMicMode(context)
        val nonSco = findNonScoExternalInput(context, audioManager)
        if (nonSco != null && btMode != VoiceprintManager.EarbudMicMode.PHONE_MIC_ONLY) {
            return nonSco.first.productName?.toString().orEmpty().ifBlank { "Headset Mic" }
        }
        val sco = findScoInputDevice(audioManager)
        if (sco != null && hasBluetoothPermission(context) && btMode != VoiceprintManager.EarbudMicMode.PHONE_MIC_ONLY) {
            val name = sco.productName?.toString().orEmpty().ifBlank { "Earbuds" }
            return if (btMode == VoiceprintManager.EarbudMicMode.ALWAYS_BT_SCO || !isMediaPlaying) {
                "$name Mic (SCO)"
            } else {
                "Phone Mic (Media Stereo Active)"
            }
        }
        return "Phone Mic"
    }

    private fun findExternalInputDevice(
        context: Context,
        audioManager: AudioManager,
        allowSco: Boolean
    ): Pair<AudioDeviceInfo, RouteKind>? {
        findNonScoExternalInput(context, audioManager)?.let { return it }
        if (allowSco && hasBluetoothPermission(context)) {
            findScoInputDevice(audioManager)?.let { return it to RouteKind.CLASSIC_BT_SCO }
        }
        return null
    }

    private fun findNonScoExternalInput(
        context: Context,
        audioManager: AudioManager
    ): Pair<AudioDeviceInfo, RouteKind>? {
        val inputs = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        } catch (_: Exception) {
            return null
        }
        // Prefer wired/USB headset first, then BLE Audio headset (API 33+)
        val wired = inputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
        if (wired != null) return wired to RouteKind.WIRED_OR_USB_HEADSET

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && hasBluetoothPermission(context)) {
            val ble = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
            if (ble != null) return ble to RouteKind.BLE_HEADSET
        }
        return null
    }

    private fun findScoInputDevice(audioManager: AudioManager): AudioDeviceInfo? {
        val inputs = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        } catch (_: Exception) {
            return null
        }
        return inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
    }

    @Suppress("DEPRECATION")
    private fun tryActivateBluetoothSco(audioManager: AudioManager): Boolean {
        return try {
            val modeNow = audioManager.mode
            if (modeNow == AudioManager.MODE_IN_CALL) return false

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val commDevs = audioManager.availableCommunicationDevices
                val target = commDevs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                    ?: commDevs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                    ?: return false
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                val ok = audioManager.setCommunicationDevice(target)
                if (!ok) {
                    audioManager.mode = AudioManager.MODE_NORMAL
                } else {
                    try { Thread.sleep(160L) } catch (_: InterruptedException) {}
                }
                ok
            } else {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                audioManager.isBluetoothScoOn = true
                audioManager.startBluetoothSco()
                try { Thread.sleep(220L) } catch (_: InterruptedException) {}
                true
            }
        } catch (e: Exception) {
            JarvisLogStore.log("MIC_ROUTE_WARN", "BT SCO activation failed: ${e.message}")
            false
        }
    }

    @Suppress("DEPRECATION")
    fun releaseBluetoothSco(audioManager: AudioManager) {
        try {
            if (audioManager.mode == AudioManager.MODE_IN_CALL) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
            }
            if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Exception) {
        }
    }

    private fun tryBuildAudioRecord(source: Int, sampleRate: Int, bufferSize: Int): AudioRecord? {
        return try {
            val ar = AudioRecord(
                source,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
            if (ar.state == AudioRecord.STATE_INITIALIZED) ar else {
                ar.release()
                null
            }
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun trySetPreferredDevice(audioRecord: AudioRecord, device: AudioDeviceInfo): Boolean {
        return try {
            audioRecord.setPreferredDevice(device)
        } catch (_: Exception) {
            false
        }
    }

    private fun supportsUnprocessed(audioManager: AudioManager): Boolean {
        return try {
            audioManager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        } catch (_: Exception) {
            false
        }
    }

    fun hasBluetoothPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }
}
