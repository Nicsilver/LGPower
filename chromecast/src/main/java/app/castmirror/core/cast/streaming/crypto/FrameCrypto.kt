package app.castmirror.core.cast.streaming.crypto

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cast Streaming payload encryption: **AES-128-CTR, one keystream per frame**, ported from
 * `openscreen:cast/streaming/impl/frame_crypto.cc`.
 *
 * Encryption is per frame, not per packet: the whole access unit is encrypted as one contiguous
 * CTR stream and only then chopped into RTP payload chunks, so the keystream continues across
 * packet boundaries. Never encrypt a packet payload independently.
 *
 * IV layout: bytes 0..15 zero; bytes 8..11 hold the **full 32-bit** logical `frameId` big-endian
 * (not the 8-bit wire value); then all 16 bytes are XORed with `aesIvMask`. Bytes 12..15 are CTR's
 * counter region and start at `ivMask[12..15]` rather than zero — harmless, since CTR increments
 * the whole 128-bit block.
 *
 * CTR is a stream cipher: ciphertext length equals plaintext length. No padding, MAC or
 * authentication tag — Cast Streaming provides confidentiality only.
 */
class FrameCrypto(aesKey: ByteArray, aesIvMask: ByteArray) {

    init {
        require(aesKey.size == 16) { "aesKey must be 16 bytes, was ${aesKey.size}" }
        require(aesIvMask.size == 16) { "aesIvMask must be 16 bytes, was ${aesIvMask.size}" }
    }

    private val keySpec = SecretKeySpec(aesKey.copyOf(), "AES")
    private val ivMask = aesIvMask.copyOf()
    private val cipher = Cipher.getInstance(TRANSFORM)

    /** Builds the 16-byte AES-CTR counter block for the full 32-bit logical [frameId]. */
    fun ivFor(frameId: Int): ByteArray {
        val iv = ByteArray(16)
        iv[8] = ((frameId ushr 24) and 0xFF).toByte()
        iv[9] = ((frameId ushr 16) and 0xFF).toByte()
        iv[10] = ((frameId ushr 8) and 0xFF).toByte()
        iv[11] = (frameId and 0xFF).toByte()
        for (i in 0 until 16) iv[i] = (iv[i].toInt() xor ivMask[i].toInt()).toByte()
        return iv
    }

    /** Encrypts a whole access unit (full 32-bit [frameId]); ciphertext has the same length. */
    fun encrypt(frameId: Int, plaintext: ByteArray): ByteArray = crypt(frameId, plaintext)

    private fun crypt(frameId: Int, data: ByteArray): ByteArray = synchronized(cipher) {
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, IvParameterSpec(ivFor(frameId)))
        cipher.doFinal(data)
    }

    companion object {
        /** JCE transform Cast Streaming uses. */
        const val TRANSFORM = "AES/CTR/NoPadding"
    }
}
