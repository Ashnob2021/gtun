package com.ashnob.gtun

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Settings persisted locally. The key is AES-GCM encrypted with an AndroidKeyStore key. */
class Store(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("gtun", Context.MODE_PRIVATE)

    var relays: List<String>
        get() = prefs.getString("relays", "")!!.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        set(v) { prefs.edit().putString("relays", v.joinToString("\n")).apply() }

    /** Chosen Google SNI for fronting; script.google.com = direct. */
    var sni: String
        get() = SniOptions.normalize(prefs.getString("sni", SniOptions.DEFAULT))
        set(v) { prefs.edit().putString("sni", SniOptions.normalize(v)).apply() }

    var key: String
        get() = decrypt(prefs.getString("key_enc", "") ?: "")
        set(v) { prefs.edit().putString("key_enc", encrypt(v)).apply() }

    /** Relay calls made today (local date), for the 20,000/day quota meter. */
    fun callsToday(): Int {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        return if (prefs.getString("calls_date", "") == today) prefs.getInt("calls", 0) else 0
    }

    @Synchronized fun addCalls(n: Int) {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val cur = if (prefs.getString("calls_date", "") == today) prefs.getInt("calls", 0) else 0
        prefs.edit().putString("calls_date", today).putInt("calls", cur + n).apply()
    }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry("gtun_key", null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder("gtun_key", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
        } catch (e: Exception) { "" }
    }

    private fun decrypt(stored: String): String {
        if (stored.isEmpty() || !stored.contains(":")) return ""
        return try {
            val (ivB64, ctB64) = stored.split(":", limit = 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Exception) { "" }
    }
}
