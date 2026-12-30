package com.henry.kite.airplay.session

import com.henry.kite.airplay.discovery.WifiNetworkResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the AirPlay playout profiles and the local-network selection/bind diagnostics.
 *
 * The LG G4 uses the legacy HAP mirroring path (`modern=false, legacyHap=true`), where
 * [MirrorPlayout] is not applied at all: legacy video carries raw capture timestamps and
 * legacy audio syncs RTP to "now". On this TV AirPlay is therefore already near-native and
 * there is no 75/85 ms lead to trim. [MirrorPlayout.NORMAL] is nevertheless pinned because
 * modern receivers use it, and it must not be swapped to [MirrorPlayout.WIFI] just because
 * the phone's process was bound to Wi-Fi to bypass a VPN.
 */
class MirrorPlayoutTest {

    @Test
    fun normalProfileKeepsDoubletakeLeads() {
        assertEquals(85, MirrorPlayout.NORMAL.audioMs)
        assertEquals(75, MirrorPlayout.NORMAL.videoMs)
        assertEquals(85 * 44_100 / 1_000, MirrorPlayout.NORMAL.audioSamples)
        // Audio stays 10 ms behind video, as in doubletake's NORMAL profile.
        assertEquals(10, MirrorPlayout.NORMAL.audioMs - MirrorPlayout.NORMAL.videoMs)
    }

    @Test
    fun wifiProfileIsSlowerAndMustNotBeSelectedByProcessBinding() {
        assertEquals(170, MirrorPlayout.WIFI.audioMs)
        assertEquals(100, MirrorPlayout.WIFI.videoMs)
        assertEquals(170 * 44_100 / 1_000, MirrorPlayout.WIFI.audioSamples)
        assertTrue(
            "WIFI is for a receiver reached over a wireless link, not a phone-side bind result",
            MirrorPlayout.WIFI.audioMs > MirrorPlayout.NORMAL.audioMs &&
                MirrorPlayout.WIFI.videoMs > MirrorPlayout.NORMAL.videoMs,
        )
    }

    @Test
    fun localNetworkSelectionRejectsVpnAndRequiresIpv4() {
        val vpn = candidate(id = 1, transport = WifiNetworkResolver.Transport.OTHER, isVpn = true)
        assertNull(WifiNetworkResolver.chooseLocalNetwork(listOf(vpn)))

        val wifiWithoutIpv4 = candidate(id = 2, hasIpv4 = false)
        assertNull(WifiNetworkResolver.chooseLocalNetwork(listOf(wifiWithoutIpv4)))

        val wifi = candidate(id = 3)
        assertEquals(wifi, WifiNetworkResolver.chooseLocalNetwork(listOf(vpn, wifi)))
    }

    @Test
    fun localNetworkSelectionPrefersDefaultRouteAndInternetForDualNetworks() {
        val secondaryWifi = candidate(
            id = 10,
            transport = WifiNetworkResolver.Transport.WIFI,
            hasDefaultRoute = false,
            hasInternet = false,
        )
        val primaryWifi = candidate(
            id = 11,
            transport = WifiNetworkResolver.Transport.WIFI,
            hasDefaultRoute = true,
            hasInternet = true,
        )
        val ethernet = candidate(
            id = 12,
            transport = WifiNetworkResolver.Transport.ETHERNET,
            hasDefaultRoute = true,
            hasInternet = true,
        )
        val chosen = WifiNetworkResolver.chooseLocalNetwork(listOf(secondaryWifi, ethernet, primaryWifi))
        assertEquals(primaryWifi, chosen)
    }

    @Test
    fun bindFailureHintExplainsSecureVpnDenialAndUserFix() {
        val hint = WifiNetworkResolver.bindFailureHint(
            vpnActive = true,
            exception = null,
            localCandidateCount = 1,
        )
        assertTrue(hint.contains("non-bypassable"))
        assertTrue(hint.contains("exclude LG Power", ignoreCase = true))
        assertTrue(hint.contains("bypassable VPN", ignoreCase = true))
    }

    @Test
    fun bindFailureHintNamesSecurityExceptionAndMissingLocalNetwork() {
        val denied = WifiNetworkResolver.bindFailureHint(
            vpnActive = false,
            exception = SecurityException("missing permission"),
            localCandidateCount = 1,
        )
        assertTrue(denied.contains("SecurityException"))
        assertTrue(denied.contains("missing permission"))

        val none = WifiNetworkResolver.bindFailureHint(
            vpnActive = false,
            exception = null,
            localCandidateCount = 0,
        )
        assertTrue(none.contains("no non-VPN Wi-Fi/Ethernet network"))
    }

    private fun candidate(
        id: Int,
        transport: WifiNetworkResolver.Transport = WifiNetworkResolver.Transport.WIFI,
        hasIpv4: Boolean = true,
        hasInternet: Boolean = true,
        validated: Boolean = false,
        hasDefaultRoute: Boolean = true,
        isVpn: Boolean = false,
    ) = WifiNetworkResolver.Candidate(
        id = id,
        transport = transport,
        hasIpv4 = hasIpv4,
        hasInternet = hasInternet,
        validated = validated,
        hasDefaultRoute = hasDefaultRoute,
        isVpn = isVpn,
    )
}
