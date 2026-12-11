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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Dynamically routes AudioRecord input to connected headset/earbud microphones so
 * close-talk earbud mics (3-8cm from user's mouth) are used instead of the distant phone mic,
 * without triggering infinite reopen loops or -24dB raw UNPROCESSED volume starvation.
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

    private val callbackExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "JarvisBtCommListener").apply { isDaemon = true }
    }

    fun reportScoFailureCooldown(durationMs: Long = 60_000L) {
        scoCooldownUntilMs = System.currentTimeMillis() + durationMs
        JarvisLogStore.log(
            "MIC_ROUTE",
            "Bluetooth SCO unavailable/muted; keeping built-in mic active for ${durationMs / 1000}s."
        )
    }

    fun isScoInCooldown(): Boolean = System.currentTimeMillis() < scoCooldownUntilMs

    /**
     * Authoritative check shared by both openBestAudioRecord() and PassiveVoiceCaptureEngine's
     * route watchdog so built-in mic NEVER ping-pongs when SCO is in cooldown or media is playing.
     */
    fun isExternalRouteEligible(
        context: Context,
        audioManager: AudioManager,
        isMediaPlaying: Boolean
    ): Boolean {
        val btMode = VoiceprintManager.getEarbudMicMode(context)
        if (btMode == VoiceprintManager.EarbudMicMode.PHONE_MIC_ONLY) return false
        if (findNonScoExternalInput(context, audioManager) != null) return true
        val allowSco = (btMode == VoiceprintManager.EarbudMicMode.ALWAYS_BT_SCO || !isMediaPlaying) &&
            !isScoInCooldown() &&
            hasBluetoothPermission(context)
        return allowSco && findScoInputDevice(audioManager) != null && hasActiveScoCommDevice(audioManager)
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
        val allowExternalAny = btEarbudMode != VoiceprintManager.EarbudMicMode.PHONE_MIC_ONLY
        val allowClassicSco = when (btEarbudMode) {
            VoiceprintManager.EarbudMicMode.ALWAYS_BT_SCO -> true
            VoiceprintManager.EarbudMicMode.SMART_AUTO -> !isMediaPlaying
            VoiceprintManager.EarbudMicMode.PHONE_MIC_ONLY -> false
        } && !isScoInCooldown()

        // 1. Try Wired / USB or LE Audio headset first (zero A2DP quality impact, uses VOICE_RECOGNITION gain)
        if (allowExternalAny) {
            val nonScoHeadset = findNonScoExternalInput(context, audioManager)
            if (nonScoHeadset != null) {
                val (device, kind) = nonScoHeadset
                val sources = intArrayOf(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    MediaRecorder.AudioSource.MIC
                )
                for (src in sources) {
                    val ar = tryBuildAudioRecord(src, sampleRate, bufferSize) ?: continue
                    if (trySetPreferredDevice(ar, device)) {
                        val label = device.productName?.toString().orEmpty().ifBlank { kind.name }
                        return MicSession(
                            audioRecord = ar,
                            routeKind = kind,
                            deviceLabel = label,
                            scoActivated = false,
                            usesUnprocessedSource = false
                        )
                    }
                    try { ar.release() } catch (_: Exception) {}
                }
            }
        }

        // 2. Try Classic Bluetooth Earbuds (HFP SCO) ONLY when genuine SCO communication device confirms active
        if (allowClassicSco && hasBluetoothPermission(context) && hasActiveScoCommDevice(audioManager)) {
            val scoInput = findScoInputDevice(audioManager)
            if (scoInput != null) {
                val scoReady = tryActivateBluetoothScoAndWait(audioManager)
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
                    reportScoFailureCooldown()
                } else {
                    reportScoFailureCooldown()
                }
            }
        }

        // 3. Built-in device mic: ALWAYS use VOICE_RECOGNITION -> MIC (CDD-calibrated gain, preserves soft speech)
        // NOTE: Do NOT use UNPROCESSED here — on OnePlus/Qualcomm HALs it drops sensitivity by ~24dB!
        val builtInSources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (src in builtInSources) {
            val ar = tryBuildAudioRecord(src, sampleRate, bufferSize) ?: continue
            return MicSession(
                audioRecord = ar,
                routeKind = RouteKind.BUILT_IN_MIC,
                deviceLabel = if (src == MediaRecorder.AudioSource.VOICE_RECOGNITION) "Phone Mic (VR+GTCRN)" else "Phone Mic (MIC+GTCRN)",
                scoActivated = false,
                usesUnprocessedSource = false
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
        if (sco != null && hasActiveScoCommDevice(audioManager) && hasBluetoothPermission(context) &&
            btMode != VoiceprintManager.EarbudMicMode.PHONE_MIC_ONLY
        ) {
            val name = sco.productName?.toString().orEmpty().ifBlank { "Earbuds" }
            return when {
                isScoInCooldown() -> "Phone Mic (BT SCO Standby)"
                btMode == VoiceprintManager.EarbudMicMode.ALWAYS_BT_SCO || !isMediaPlaying -> "$name Mic (SCO)"
                else -> "Phone Mic (Media Stereo Active)"
            }
        }
        return "Phone Mic"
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

    private fun hasActiveScoCommDevice(audioManager: AudioManager): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return try {
                val devs = audioManager.availableCommunicationDevices
                devs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            } catch (_: Exception) {
                false
            }
        }
        return try {
            val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            inputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        } catch (_: Exception) {
            false
        }
    }

    private fun findScoInputDevice(audioManager: AudioManager): AudioDeviceInfo? {
        val inputs = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        } catch (_: Exception) {
            return null
        }
        val scoDevices = inputs.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        if (scoDevices.isEmpty()) return null
        // Prefer real paired BT device with MAC address over virtual phone-model HAL stubs
        return scoDevices.firstOrNull {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && it.address.isNotBlank()
        } ?: scoDevices.firstOrNull()
    }

    @Suppress("DEPRECATION")
    private fun tryActivateBluetoothScoAndWait(audioManager: AudioManager): Boolean {
        return try {
            val modeNow = audioManager.mode
            if (modeNow == AudioManager.MODE_IN_CALL) return false

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val commDevs = audioManager.availableCommunicationDevices
                val target = commDevs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                    ?: return false

                if (audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                    return true
                }

                val latch = CountDownLatch(1)
                val listener = AudioManager.OnCommunicationDeviceChangedListener { dev ->
                    if (dev?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                        latch.countDown()
                    }
                }
                audioManager.addOnCommunicationDeviceChangedListener(callbackExecutor, listener)
                return try {
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    val reqOk = audioManager.setCommunicationDevice(target)
                    if (!reqOk) {
                        releaseBluetoothSco(audioManager)
                        false
                    } else {
                        latch.await(1500L, TimeUnit.MILLISECONDS)
                        val activeType = audioManager.communicationDevice?.type
                        if (activeType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                            true
                        } else {
                            JarvisLogStore.log("MIC_ROUTE_WARN", "BT SCO handshake did not confirm within 1.5s (active=$activeType).")
                            releaseBluetoothSco(audioManager)
                            false
                        }
                    }
                } finally {
                    try {
                        audioManager.removeOnCommunicationDeviceChangedListener(listener)
                    } catch (_: Exception) {
                    }
                }
            } else {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                audioManager.isBluetoothScoOn = true
                audioManager.startBluetoothSco()
                try { Thread.sleep(650L) } catch (_: InterruptedException) {}
                true
            }
        } catch (e: Exception) {
            JarvisLogStore.log("MIC_ROUTE_WARN", "BT SCO activation failed: ${e.message}")
            releaseBluetoothSco(audioManager)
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
