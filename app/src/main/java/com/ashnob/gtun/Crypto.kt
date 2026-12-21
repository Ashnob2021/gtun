package com.ashnob.gtun

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * End-to-end encryption between the app and the Worker (protocol v2).
 *
 * AES-256-GCM both directions. Key material is SHA-256 of the key string
 * the user entered; the key string itself is never transmitted, so the
 * Google Apps Script relay only ever sees ciphertext. Envelope is JSON:
 * {"v":2,"n":"<base64 12-byte nonce>","c":"<base64 ciphertext+tag>"}.
 * AAD separates directions so a request can never be replayed as a reply.
 */
object GtCrypto {
    const val AAD_REQ = "gtun-v2-req"
    const val AAD_RESP = "gtun-v2-resp"
    private val random = SecureRandom()

    fun keyBytes(key: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))

    /** Returns (nonce, ciphertext) for [plaintext]. */
    fun encrypt(key: String, aad: String, plaintext: ByteArray): Pair<ByteArray, ByteArray> {
        val nonce = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes(key), "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        return nonce to cipher.doFinal(plaintext)
    }

    /** Throws on wrong key, wrong AAD or tampering (GCM tag check). */
    fun decrypt(key: String, aad: String, nonce: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes(key), "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(ciphertext)
    }

    fun envelope(key: String, aad: String, plaintextJson: String): String {
        val (nonce, ct) = encrypt(key, aad, plaintextJson.toByteArray(Charsets.UTF_8))
        val enc = Base64.getEncoder()
        return "{\"v\":2,\"n\":\"${enc.encodeToString(nonce)}\",\"c\":\"${enc.encodeToString(ct)}\"}"
    }

    /** Parse an envelope JSON string and return the plaintext JSON string. */
    fun openEnvelope(key: String, aad: String, envelopeJson: String): String {
        // Minimal field extraction: the envelope is machine-generated with
        // fixed keys, and this keeps GtCrypto free of Android's org.json so
        // unit tests run on the JVM.
        fun field(name: String): String {
            val m = Regex("\"$name\"\\s*:\\s*\"([A-Za-z0-9+/=]+)\"").find(envelopeJson)
                ?: throw IllegalArgumentException("bad envelope")
            return m.groupValues[1]
        }
        if (!Regex("\"v\"\\s*:\\s*2").containsMatchIn(envelopeJson))
            throw IllegalArgumentException("bad envelope version")
        val dec = Base64.getDecoder()
        val plain = decrypt(key, aad, dec.decode(field("n")), dec.decode(field("c")))
        return plain.toString(Charsets.UTF_8)
    }
}
