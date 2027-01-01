package com.jarvis.assistant.voice

import android.media.AudioManager
import android.media.MediaRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicAudioRouterTest {

    @Test
    fun isRealCallMode_ignoresCommModeWhenJarvisOwnsBluetoothRoute() {
        assertTrue(MicAudioRouter.isRealCallMode(AudioManager.MODE_IN_CALL, ownsAudioRoute = true))
        assertTrue(MicAudioRouter.isRealCallMode(AudioManager.MODE_IN_CALL, ownsAudioRoute = false))
        assertTrue(MicAudioRouter.isRealCallMode(AudioManager.MODE_IN_COMMUNICATION, ownsAudioRoute = false))
        assertFalse(MicAudioRouter.isRealCallMode(AudioManager.MODE_IN_COMMUNICATION, ownsAudioRoute = true))
        assertFalse(MicAudioRouter.isRealCallMode(AudioManager.MODE_NORMAL, ownsAudioRoute = false))
    }

    @Test
    fun selectAudioSource_usesVoiceCommunicationForBluetoothOnly() {
        assertEquals(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MicAudioRouter.selectAudioSource(true))
        assertEquals(MediaRecorder.AudioSource.VOICE_RECOGNITION, MicAudioRouter.selectAudioSource(false))
    }

    @Test
    fun shouldUseBluetooth_respectsModeDeviceAndPermission() {
        assertTrue(MicAudioRouter.shouldUseBluetooth(MicAudioRouter.InputMode.AUTO, hasBluetoothDevice = true, hasPermission = true))
        assertTrue(MicAudioRouter.shouldUseBluetooth(MicAudioRouter.InputMode.BUDS, hasBluetoothDevice = true, hasPermission = true))
        assertFalse(MicAudioRouter.shouldUseBluetooth(MicAudioRouter.InputMode.PHONE, hasBluetoothDevice = true, hasPermission = true))
        assertFalse(MicAudioRouter.shouldUseBluetooth(MicAudioRouter.InputMode.AUTO, hasBluetoothDevice = false, hasPermission = true))
        assertFalse(MicAudioRouter.shouldUseBluetooth(MicAudioRouter.InputMode.BUDS, hasBluetoothDevice = true, hasPermission = false))
    }
}
