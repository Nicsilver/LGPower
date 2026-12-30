package com.henry.kite.airplay.discovery

import java.net.InetAddress

/**
 * A receiver found on the network, built from one `_airplay._tcp` service record
 * or a direct `/info` probe.
 */
data class AirPlayReceiver(
    /** Friendly name from the service instance, e.g. "Living Room". */
    val name: String,
    val address: InetAddress,
    val port: Int,
    /** `deviceid` TXT key: the receiver's MAC address as a string. Stable identity. */
    val deviceId: String?,
    /** `model` TXT key, e.g. "AppleTV14,1" or "UxPlay". */
    val model: String?,
    /** `srcvers` TXT key: the AirPlay source version, e.g. "770.8.1". */
    val sourceVersion: String?,
    /** `pi` TXT key: public identifier, a UUID. */
    val publicIdentifier: String?,
    /** `pk` TXT key: the receiver's long-term Ed25519 public key, hex encoded. */
    val publicKeyHex: String?,
    val features: FeatureFlags,
    /** Every TXT key, kept so unparsed fields stay inspectable while debugging. */
    val txtRecords: Map<String, String> = emptyMap(),
) {
    /** Stable key for persisting credentials; falls back to host:port if no deviceid. */
    val stableId: String get() = deviceId ?: "${address.hostAddress}:$port"

    /**
     * `pw` TXT key, or the password bit (0x4) of `sf`: the receiver wants an
     * AirPlay password before any RTSP traffic succeeds.
     */
    val requiresPassword: Boolean
        get() = txtRecords["pw"]?.equals("true", ignoreCase = true)
            ?: (txtRecords["sf"]?.toIntOrNull(16)?.and(SF_PASSWORD_FLAG) != 0)

    /** Which pairing path the session should take. */
    val pairingPath: PairingPath
        get() = when {
            features.supportsUnifiedPairSetup -> PairingPath.HAP
            features.supportsLegacyPairing -> PairingPath.LEGACY
            else -> PairingPath.NONE
        }

    override fun toString(): String =
        "$name (${model ?: "Unknown model"}) at ${address.hostAddress}:$port via $pairingPath"
}

enum class PairingPath {
    /** pair-setup / pair-verify with SRP6a-SHA512, Ed25519 and ChaCha20-Poly1305. */
    HAP,

    /** Older SHA-1 SRP flow. Kept for detection; not the path this project targets. */
    LEGACY,

    /** Receiver advertises no pairing at all, e.g. a stock UxPlay build. */
    NONE,
}

private const val SF_PASSWORD_FLAG = 0x4
