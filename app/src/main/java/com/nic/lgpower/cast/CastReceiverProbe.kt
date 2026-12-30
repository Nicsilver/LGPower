package com.nic.lgpower.cast

import com.henry.kite.airplay.discovery.AirPlayReceiver
import com.henry.kite.airplay.discovery.FeatureFlags
import com.henry.kite.airplay.plist.BinaryPlistReader
import com.henry.kite.airplay.plist.asDict
import com.henry.kite.airplay.plist.asLong
import com.henry.kite.airplay.plist.asString
import com.henry.kite.airplay.rtsp.RtspClient
import com.henry.kite.airplay.rtsp.RtspRequest
import java.io.IOException
import java.net.InetAddress

/**
 * Builds an AirPlay receiver for the TV LGPower already knows.
 *
 * LGPower stores the webOS TV's IP, not an mDNS service record. The TV's
 * AirPlay receiver answers `GET /info` on port 7000 with the feature bits,
 * device id and model the session needs, so we do not depend on multicast
 * discovery or on a VLAN allowing mDNS.
 */
object CastReceiverProbe {

    const val AIRPLAY_PORT = 7000

    suspend fun probe(ip: String, fallbackName: String): AirPlayReceiver {
        val address = InetAddress.getByName(ip)
        val client = RtspClient(address, AIRPLAY_PORT, "LG Power")
        try {
            client.connect()
            val response = client.send(
                RtspRequest(
                    "GET",
                    "/info",
                    headers = mapOf("Content-Type" to "application/x-apple-binary-plist"),
                ),
            )
            if (!response.isSuccess) {
                throw IOException("AirPlay receiver answered ${response.statusCode} ${response.reason}")
            }
            val dict = runCatching { BinaryPlistReader.read(response.body).asDict() }.getOrNull()
                ?: throw IOException("AirPlay receiver returned an invalid /info response")
            val features = dict["features"]?.asLong() ?: 0L
            val deviceId = dict["deviceID"].asString() ?: dict["deviceid"].asString()
            val name = dict["name"].asString()?.takeIf { it.isNotBlank() } ?: fallbackName
            return AirPlayReceiver(
                name = name,
                address = address,
                port = AIRPLAY_PORT,
                deviceId = deviceId,
                model = dict["model"].asString(),
                sourceVersion = dict["sourceVersion"].asString(),
                publicIdentifier = dict["pi"].asString(),
                publicKeyHex = null,
                features = FeatureFlags(features),
                txtRecords = emptyMap(),
            )
        } finally {
            runCatching { client.close() }
        }
    }
}
