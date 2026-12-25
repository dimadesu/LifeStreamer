package com.dimadesu.lifestreamer.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkUtilsTest {
    @Test
    fun recognizesPrivateAndLinkLocalHosts() {
        listOf(
            "localhost",
            "camera.local",
            "127.0.0.1",
            "10.0.0.4",
            "172.16.0.1",
            "172.31.255.254",
            "192.168.1.10",
            "169.254.1.2",
            "::1",
            "[fe80::1]",
            "fd12:3456::1"
        ).forEach { assertTrue(it, NetworkUtils.isLocalHost(it)) }
    }

    @Test
    fun rejectsPublicAndInvalidHosts() {
        listOf(
            "",
            "stream.example.com",
            "8.8.8.8",
            "172.15.0.1",
            "172.32.0.1",
            "192.167.1.1",
            "999.1.1.1"
        ).forEach { assertFalse(it, NetworkUtils.isLocalHost(it)) }
    }
}
