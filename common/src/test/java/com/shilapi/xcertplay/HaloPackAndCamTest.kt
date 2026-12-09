package com.shilapi.xcertplay

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Unit tests for Rear-View stream policy, BLE Pack Radar beacon codec, and Pack Mesh Intercom framing/VOX. */
class HaloPackAndCamTest {
    @Before fun setUp() {
        HaloRearCamState.reset()
        HaloPackRadarState.reset()
        HaloPackIntercomState.reset()
    }

    @Test fun rearCamAllowsOnlyPrivateLocalNetworkStreamUrls() {
        assertTrue(HaloRearCamState.isAllowedLocalStreamUrl("http://10.5.5.9:8080/live/amba.m3u8"))
        assertTrue(HaloRearCamState.isAllowedLocalStreamUrl("http://192.168.42.1/live.mjpg"))
        assertTrue(HaloRearCamState.isAllowedLocalStreamUrl("http://172.16.1.20:8080/video"))
        assertTrue(HaloRearCamState.isAllowedLocalStreamUrl("http://127.0.0.1:8080/mjpeg"))
        assertFalse(HaloRearCamState.isAllowedLocalStreamUrl("https://evil.example/stream.mjpg"))
        assertFalse(HaloRearCamState.isAllowedLocalStreamUrl("http://8.8.8.8/stream"))
        assertFalse(HaloRearCamState.isAllowedLocalStreamUrl("file:///etc/passwd"))
        assertFalse(HaloRearCamState.isAllowedLocalStreamUrl(""))
    }

    @Test fun packBeaconCodecRoundTripsGpsAndFlagsWithin16Bytes() {
        val hash = PackBeaconCodec.packHash("ALPS26")
        assertNotEquals(0, hash)
        assertEquals(hash, PackBeaconCodec.packHash(" alps26 "))
        val original = PackBeaconCodec.Beacon(
            packHash = hash,
            riderId = 4219,
            speedKmh = 94,
            flags = PackBeaconCodec.FLAG_INTERCOM or PackBeaconCodec.FLAG_CRASH_ALERT,
            lat = 46.51972,
            lon = 7.98214,
        )
        val encoded = PackBeaconCodec.encode(original)
        assertEquals(16, encoded.size)
        val decoded = requireNotNull(PackBeaconCodec.decode(encoded))
        assertEquals(original.packHash, decoded.packHash)
        assertEquals(original.riderId, decoded.riderId)
        assertEquals(original.speedKmh, decoded.speedKmh)
        assertEquals(original.flags, decoded.flags)
        assertEquals(46.51972, requireNotNull(decoded.lat), 0.0001)
        assertEquals(7.98214, requireNotNull(decoded.lon), 0.0001)
    }

    @Test fun packBeaconEstimatesDistanceAndAheadBehindPosition() {
        // Heading North (0 deg): peer ~111m north is "ahead", ~111m south is "behind"
        val distNorth = PackBeaconCodec.estimateDistanceMeters(37.0000, -122.0000, 37.0010, -122.0000, -70)
        assertTrue("Expected ~111m, got $distNorth", distNorth in 105..118)
        assertEquals("ahead", PackBeaconCodec.relativePosition(37.0000, -122.0000, 0f, 37.0010, -122.0000))
        assertEquals("behind", PackBeaconCodec.relativePosition(37.0000, -122.0000, 0f, 36.9990, -122.0000))
        // Without GPS, RSSI fallback produces a reasonable positive meter distance
        val rssiDist = PackBeaconCodec.estimateDistanceMeters(null, null, null, null, -78)
        assertTrue(rssiDist in 2..300)
    }

    @Test fun packAudioCodecFramesPcmAndDetectsVoiceEnergy() {
        val silence = ByteArray(PackAudioCodec.FRAME_BYTES)
        assertFalse(PackAudioCodec.isVoiceActive(silence, silence.size))

        val speech = ByteArray(PackAudioCodec.FRAME_BYTES)
        for (i in speech.indices step 2) {
            val sample = 2400
            speech[i] = (sample and 0xFF).toByte()
            speech[i + 1] = ((sample shr 8) and 0xFF).toByte()
        }
        assertTrue(PackAudioCodec.isVoiceActive(speech, speech.size))

        val framed = PackAudioCodec.encode(0x1234, 77, 9, speech)
        val decoded = requireNotNull(PackAudioCodec.decode(framed, framed.size))
        assertEquals(0x1234, decoded.packHash)
        assertEquals(77, decoded.senderId)
        assertEquals(9, decoded.seq)
        assertArrayEquals(speech, decoded.pcm)
    }
}
