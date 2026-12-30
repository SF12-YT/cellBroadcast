package com.android.cb

import org.junit.Test
import org.junit.Assert.assertTrue

class TransportConfigTest {
    @Test
    fun rejectsPlainHttpEndpoints() {
        try {
            TransportConfig.validate("http://example.test", "device-1", "1234567890123456")
            throw AssertionError("HTTP must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("HTTPS"))
        }
    }

    @Test
    fun rejectsUnsafeDeviceIdentifiers() {
        try {
            TransportConfig.validate("https://example.test", "../other-device", "1234567890123456")
            throw AssertionError("Path-like device IDs must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("device ID"))
        }
    }

    @Test
    fun acceptsValidHttpsConfiguration() {
        TransportConfig.validate("https://example.test/api", "phone-01", "1234567890123456")
    }
}
