package com.jarvis.assistant.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.jarvis.assistant.debug.JarvisLogStore

/**
 * Manages microphone input routing across Bluetooth Buds (BLE Headset / SCO) and Phone mic (M1).
 *
 * CRITICAL TRAP FIX:
 * Tracks [jarvisOwnsAudioRoute] so that switching AudioManager into communication mode for
 * Bluetooth buds capture NEVER causes Jarvis to falsely think a real phone call is in progress.
 */
object MicAudioRouter {

    private const val PREFS_NAME = "jarvis_config"
    private const val KEY_INPUT_MODE = "mic_input_mode"

    enum class InputMode(val prefValue: String, val label: String) {
        AUTO("AUTO", "Auto (Buds > Phone)"),
        BUDS("BUDS", "Bluetooth Buds"),
        PHONE("PHONE", "Phone Mic")
    }

    data class RouteSelection(
        val useBluetooth: Boolean,
        val audioSource: Int,
        val preferredDevice: AudioDeviceInfo?,
        val deviceLabel: String
    )

    @Volatile
    var jarvisOwnsAudioRoute: Boolean = false
        private set

    @Volatile
    var activeDeviceLabel: String = "Phone Mic"
        private set

    @Volatile
    private var legacyScoStartedByUs: Boolean = false

    @Volatile
    private var commDeviceSetByUs: Boolean = false

    @Volatile
    private var btMutedFallbackUntilMs: Long = 0L

    private const val BT_MUTE_FALLBACK_COOLDOWN_MS = 60_000L

    private var deviceCallback: AudioDeviceCallback? = null
    private var scoReceiver: BroadcastReceiver? = null
    private var callbackAudioManager: AudioManager? = null
    private var routeChangeCallback: (() -> Unit)? = null

    fun getInputMode(context: Context): InputMode {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_INPUT_MODE, InputMode.AUTO.prefValue)
        return InputMode.values().firstOrNull { it.prefValue == raw } ?: InputMode.AUTO
    }

    fun setInputMode(context: Context, mode: InputMode) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_INPUT_MODE, mode.prefValue)
            .apply()
        btMutedFallbackUntilMs = 0L
        JarvisLogStore.log("AUDIO_ROUTE", "Mic input mode updated to ${mode.prefValue}")
    }

    /**
     * Called when Bluetooth SCO stream produces digital zeros (common on OnePlus CPH2467 HAL).
     * Temporarily falls back to Phone Mic so soft voice isn't silently dropped.
     */
    fun notifyBluetoothMuted(audioManager: AudioManager) {
        if (!jarvisOwnsAudioRoute) return
        btMutedFallbackUntilMs = System.currentTimeMillis() + BT_MUTE_FALLBACK_COOLDOWN_MS
        releaseRoute(audioManager)
        activeDeviceLabel = "Phone Mic (BT muted fallback)"
        safeLog("BT stream muted (digital zero); falling back to Phone Mic for 60s.")
    }

    internal fun isBtFallbackActive(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs < btMutedFallbackUntilMs

    fun hasBluetoothConnectPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    /**
     * Pure helper for unit testing the call-mode trap fix (M1).
     */
    internal fun isRealCallMode(audioMode: Int, ownsAudioRoute: Boolean): Boolean {
        if (audioMode == AudioManager.MODE_IN_CALL) return true
        if (audioMode == AudioManager.MODE_IN_COMMUNICATION && !ownsAudioRoute) return true
        return false
    }

    /**
     * Returns true ONLY when an actual phone/VoIP call is active — NOT when Jarvis itself
     * activated communication mode for Bluetooth earbuds mic routing.
     */
    fun isRealPhoneCallActive(audioManager: AudioManager): Boolean {
        return try {
            isRealCallMode(audioManager.mode, jarvisOwnsAudioRoute)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Pure helper for choosing AudioSource based on whether Bluetooth buds mic is active.
     */
    internal fun selectAudioSource(useBluetooth: Boolean): Int {
        return if (useBluetooth) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
    }

    /**
     * Pure helper to decide whether Bluetooth routing should be attempted for a given mode.
     */
    internal fun shouldUseBluetooth(
        mode: InputMode,
        hasBluetoothDevice: Boolean,
        hasPermission: Boolean
    ): Boolean {
        if (!hasPermission || !hasBluetoothDevice) return false
        return mode == InputMode.AUTO || mode == InputMode.BUDS
    }

    @SuppressLint("MissingPermission")
    private fun findBluetoothCommDeviceApi31(audioManager: AudioManager): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return try {
            val devices = audioManager.availableCommunicationDevices
            // Prefer LE Audio headset when available (better audio quality), then classic BT SCO
            devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        } catch (_: Exception) {
            null
        }
    }

    private fun findBluetoothInputDeviceLegacy(audioManager: AudioManager): AudioDeviceInfo? {
        return try {
            val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            inputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Acquires Bluetooth buds mic route if requested & available, otherwise selects Phone mic.
     * Safe to call before every AudioRecord creation.
     */
    @SuppressLint("MissingPermission")
    fun prepareRoute(context: Context, audioManager: AudioManager): RouteSelection {
        val mode = getInputMode(context)
        val hasBtPerm = hasBluetoothConnectPermission(context)

        // Do not hijack route during an actual phone call
        if (isRealPhoneCallActive(audioManager)) {
            return RouteSelection(
                useBluetooth = false,
                audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION,
                preferredDevice = null,
                deviceLabel = "Phone Mic (Call Active)"
            )
        }

        val btDevice = if (isBtFallbackActive()) {
            null
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (hasBtPerm) {
                val devs = try { audioManager.availableCommunicationDevices } catch (_: Exception) { emptyList() }
                if (devs.isNotEmpty()) {
                    val summary = devs.joinToString(", ") { "${it.productName}(id=${it.id},t=${it.type})" }
                    safeLog("Comm devices: $summary")
                }
                findBluetoothCommDeviceApi31(audioManager)
            } else null
        } else {
            findBluetoothInputDeviceLegacy(audioManager)
        }

        val useBt = shouldUseBluetooth(mode, btDevice != null, hasBtPerm)
        if (!useBt || btDevice == null) {
            releaseRoute(audioManager)
            val fallbackLabel = when {
                isBtFallbackActive() -> "Phone Mic (BT muted fallback)"
                mode == InputMode.BUDS && !hasBtPerm -> "Phone Mic (BT perm missing)"
                mode == InputMode.BUDS -> "Phone Mic (Buds disconnected)"
                else -> "Phone Mic"
            }
            activeDeviceLabel = fallbackLabel
            return RouteSelection(
                useBluetooth = false,
                audioSource = selectAudioSource(false),
                preferredDevice = null,
                deviceLabel = fallbackLabel
            )
        }

        var routed = false
        val deviceName = try {
            btDevice.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Bluetooth Buds"
        } catch (_: Exception) {
            "Bluetooth Buds"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                routed = audioManager.setCommunicationDevice(btDevice)
                if (routed) {
                    commDeviceSetByUs = true
                    jarvisOwnsAudioRoute = true
                    activeDeviceLabel = "$deviceName (${if (btDevice.type == AudioDeviceInfo.TYPE_BLE_HEADSET) "BLE" else "SCO"})"
                    safeLog("Routed mic to $activeDeviceLabel via setCommunicationDevice")
                }
            } catch (e: Exception) {
                safeLog("setCommunicationDevice failed: ${e.message}")
            }
        } else {
            try {
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
                legacyScoStartedByUs = true
                jarvisOwnsAudioRoute = true
                routed = true
                activeDeviceLabel = "$deviceName (SCO)"
                safeLog("Routed mic to $activeDeviceLabel via startBluetoothSco")
            } catch (e: Exception) {
                safeLog("startBluetoothSco failed: ${e.message}")
            }
        }

        if (!routed) {
            releaseRoute(audioManager)
            activeDeviceLabel = "Phone Mic (BT fallback)"
            return RouteSelection(
                useBluetooth = false,
                audioSource = selectAudioSource(false),
                preferredDevice = null,
                deviceLabel = activeDeviceLabel
            )
        }

        return RouteSelection(
            useBluetooth = true,
            audioSource = selectAudioSource(true),
            preferredDevice = btDevice,
            deviceLabel = activeDeviceLabel
        )
    }

    fun applyPreferredDevice(audioRecord: AudioRecord, selection: RouteSelection) {
        val dev = selection.preferredDevice ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                audioRecord.setPreferredDevice(dev)
            }
        } catch (e: Exception) {
            safeLog("setPreferredDevice notice: ${e.message}")
        }
    }

    fun releaseRoute(audioManager: AudioManager) {
        if (!jarvisOwnsAudioRoute && !commDeviceSetByUs && !legacyScoStartedByUs) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && commDeviceSetByUs) {
                audioManager.clearCommunicationDevice()
                commDeviceSetByUs = false
            }
        } catch (_: Exception) {
        }
        try {
            if (legacyScoStartedByUs) {
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                legacyScoStartedByUs = false
            }
        } catch (_: Exception) {
        }
        jarvisOwnsAudioRoute = false
        activeDeviceLabel = "Phone Mic"
    }

    /**
     * Watches for Bluetooth headset connect/disconnect so AudioRecord restarts seamlessly.
     */
    fun registerDeviceWatcher(
        context: Context,
        audioManager: AudioManager,
        onRouteChanged: () -> Unit
    ) {
        unregisterDeviceWatcher(context)
        callbackAudioManager = audioManager
        routeChangeCallback = onRouteChanged

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val cb = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    if (hasRelevantBluetoothDevice(addedDevices)) {
                        btMutedFallbackUntilMs = 0L
                        safeLog("Bluetooth audio device connected; requesting recorder restart.")
                        routeChangeCallback?.invoke()
                    }
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    if (hasRelevantBluetoothDevice(removedDevices)) {
                        safeLog("Bluetooth audio device disconnected; requesting recorder restart.")
                        routeChangeCallback?.invoke()
                    }
                }
            }
            deviceCallback = cb
            try {
                audioManager.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
            } catch (_: Exception) {
            }
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED) {
                    val state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_ERROR)
                    if (state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED && jarvisOwnsAudioRoute) {
                        safeLog("BT SCO disconnected; falling back / restarting recorder.")
                        routeChangeCallback?.invoke()
                    }
                }
            }
        }
        scoReceiver = receiver
        try {
            val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.applicationContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.applicationContext.registerReceiver(receiver, filter)
            }
        } catch (_: Exception) {
        }
    }

    fun unregisterDeviceWatcher(context: Context) {
        val cb = deviceCallback
        if (cb != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                callbackAudioManager?.unregisterAudioDeviceCallback(cb)
            } catch (_: Exception) {
            }
        }
        deviceCallback = null
        callbackAudioManager = null

        val rx = scoReceiver
        if (rx != null) {
            try {
                context.applicationContext.unregisterReceiver(rx)
            } catch (_: Exception) {
            }
        }
        scoReceiver = null
        routeChangeCallback = null
    }

    private fun hasRelevantBluetoothDevice(devices: Array<out AudioDeviceInfo>?): Boolean {
        if (devices == null) return false
        return devices.any {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
    }

    private fun safeLog(msg: String) {
        try {
            JarvisLogStore.log("AUDIO_ROUTE", msg)
        } catch (_: Throwable) {
        }
    }
}
