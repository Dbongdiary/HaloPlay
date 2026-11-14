package com.shilapi.xcertplay.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReceiverLogPrivacyTest {
    @Test fun phonePayloadsAndLocationsNeverReachTheLoggingSink() {
        listOf(
            "IAP2 TX LocationInformation\n  [0] NMEA: private location\n  raw-body=bytes",
            "NMEA: location record", "latitude=12 longitude=34", "body=private content",
            "password=private", "token=private", "certificate=private", "phoneName=private",
            "TRACE private data", "PHONE private capture", "payload=private", "pair-record=private",
        ).forEach { assertNull(it, ReceiverLogPrivacy.redact(it)) }
    }

    @Test fun usefulConnectionStateSurvivesWithIdentifiersRedacted() {
        assertEquals("Connected peer=[address] local=[ip]", ReceiverLogPrivacy.redact(
            "Connected peer=AA:BB:CC:DD:EE:FF local=192.168.49.1"))
        assertEquals("mfi local signature count=2 digestBytes=32", ReceiverLogPrivacy.redact(
            "mfi local signature count=2 digestBytes=32"))
        assertEquals("Video: shown=30.0fps recoveries=0", ReceiverLogPrivacy.redact(
            "Video: shown=30.0fps recoveries=0"))
    }
}
