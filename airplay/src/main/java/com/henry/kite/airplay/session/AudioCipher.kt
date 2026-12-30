package com.henry.kite.airplay.session

import android.util.Log
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypts one audio RTP payload with AES-128-CBC. Unlike video's CTR (UxPlay
 * `raop_buffer_decrypt`): only whole 16-byte blocks are encrypted (a trailing remainder travels in
 * the clear), the IV resets per packet so lost packets are independent, and the 12-byte RTP header
 * is never encrypted. Key and IV are FairPlay `aeskey` and the SETUP `eiv`.
 */
class AudioCipher(key: ByteArray, iv: ByteArray) {

    // Frozen copies: exactly what the constructor validated, ruling out mutated-field weirdness.
    private val keyCopy: ByteArray = key.copyOf()
    private val ivCopy: ByteArray = iv.copyOf()

    init {
        require(keyCopy.size == AES_BLOCK_BYTES) { "AES key must be 16 bytes" }
        require(ivCopy.size == AES_BLOCK_BYTES) { "AES IV must be 16 bytes" }
        Log.i(TAG, "AudioCipher ready (key ${keyCopy.size}B, iv ${ivCopy.size}B)")
    }

    /**
     * Returns the payload with its block-aligned prefix encrypted. A fresh Cipher per packet makes
     * the IV reset explicit; once per ELD frame, allocation is not worth optimising away.
     */
    fun encrypt(payload: ByteArray): ByteArray {
        val alignedLength = payload.size / AES_BLOCK_BYTES * AES_BLOCK_BYTES
        if (alignedLength == 0) return payload.copyOf()

        if (firstEncrypt) {
            firstEncrypt = false
            Log.i(TAG, "first encrypt: key=${keyCopy.size}B iv=${ivCopy.size}B payload=${payload.size}B")
        }

        val cipher = Cipher.getInstance("AES/CBC/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyCopy, "AES"), IvParameterSpec(ivCopy))
        }

        val output = payload.copyOf()
        cipher.doFinal(payload, 0, alignedLength, output, 0)
        return output
    }

    private var firstEncrypt = true

    private companion object {
        const val TAG = "AudioCipher"
        const val AES_BLOCK_BYTES = 16
    }
}
