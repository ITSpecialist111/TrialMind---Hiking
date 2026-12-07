package com.trailmind.app.comms

import android.media.AudioDeviceInfo
import kotlin.test.Test
import kotlin.test.assertEquals

/** Built-in devices report the phone model (e.g. "SM-F966B") as productName, so the picker must not show it. */
class AudioDeviceLabelTest {
    @Test
    fun builtInAndWiredDevicesIgnoreThePhoneModel() {
        assertEquals("Phone earpiece", audioDeviceLabel(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, "SM-F966B"))
        assertEquals("Phone speaker", audioDeviceLabel(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "SM-F966B"))
        assertEquals("Wired headset", audioDeviceLabel(AudioDeviceInfo.TYPE_WIRED_HEADSET, "SM-F966B"))
    }

    @Test
    fun externalDevicesKeepTheirOwnName() {
        assertEquals("Bluetooth headset - Galaxy Buds3 Pro", audioDeviceLabel(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, " Galaxy Buds3 Pro "))
        assertEquals("Bluetooth LE headset", audioDeviceLabel(AudioDeviceInfo.TYPE_BLE_HEADSET, null))
        assertEquals("Audio device (type 999) - Thing", audioDeviceLabel(999, "Thing"))
    }
}
