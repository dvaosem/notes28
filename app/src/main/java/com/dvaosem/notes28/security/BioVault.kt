package com.dvaosem.notes28.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores note passwords encrypted with an Android Keystore key that can only be used
 * after a successful fingerprint/face check (BIOMETRIC_STRONG). The key is invalidated
 * when new biometrics are enrolled; stored passwords are then simply forgotten.
 */
object BioVault {
    private const val KEY = "n28_bio_v1"
    private const val PREFS = "n28_bio"
    private const val AUTH = BiometricManager.Authenticators.BIOMETRIC_STRONG

    fun available(ctx: Context): Boolean =
        BiometricManager.from(ctx).canAuthenticate(AUTH) == BiometricManager.BIOMETRIC_SUCCESS

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun safeId(id: String) = id.length in 1..200

    fun has(ctx: Context, id: String): Boolean = safeId(id) && prefs(ctx).contains("ct_$id")

    fun forget(ctx: Context, id: String) {
        if (safeId(id)) prefs(ctx).edit().remove("ct_$id").remove("iv_$id").apply()
    }

    private fun key(create: Boolean): SecretKey? {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY, null) as? SecretKey)?.let { return it }
        if (!create) return null
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .setInvalidatedByBiometricEnrollment(true)
                .build()
        )
        return gen.generateKey()
    }

    private fun dropKey() {
        try { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY) } catch (_: Exception) {}
    }

    private fun prompt(act: FragmentActivity, title: String, cipher: Cipher, done: (Cipher?) -> Unit) {
        val bp = BiometricPrompt(act, ContextCompat.getMainExecutor(act), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) { done(r.cryptoObject?.cipher) }
            override fun onAuthenticationError(code: Int, msg: CharSequence) { done(null) }
        })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle("N28 – chránená poznámka")
            .setNegativeButtonText("Použiť heslo")
            .setAllowedAuthenticators(AUTH)
            .build()
        bp.authenticate(info, BiometricPrompt.CryptoObject(cipher))
    }

    /** Encrypts and stores [pw] for note [id] after a biometric check. */
    fun save(act: FragmentActivity, id: String, pw: String, done: (Boolean) -> Unit) {
        if (!safeId(id) || pw.isEmpty() || pw.length > 1000) { done(false); return }
        val cipher = try {
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key(true)) }
        } catch (e: KeyPermanentlyInvalidatedException) {
            dropKey(); prefs(act).edit().clear().apply()
            try { Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key(true)) } } catch (_: Exception) { done(false); return }
        } catch (_: Exception) { done(false); return }
        prompt(act, "Odomykať odtlačkom", cipher) { c ->
            if (c == null) { done(false); return@prompt }
            try {
                val ct = c.doFinal(pw.toByteArray(Charsets.UTF_8))
                prefs(act).edit()
                    .putString("ct_$id", Base64.encodeToString(ct, Base64.NO_WRAP))
                    .putString("iv_$id", Base64.encodeToString(c.iv, Base64.NO_WRAP))
                    .apply()
                done(true)
            } catch (_: Exception) { done(false) }
        }
    }

    /** Asks for a biometric check and returns the stored password for note [id], or null. */
    fun load(act: FragmentActivity, id: String, done: (String?) -> Unit) {
        val p = prefs(act)
        val ct = p.getString("ct_$id", null); val iv = p.getString("iv_$id", null)
        if (!safeId(id) || ct == null || iv == null) { done(null); return }
        val k = try { key(false) } catch (_: Exception) { null }
        if (k == null) { p.edit().clear().apply(); done(null); return }
        val cipher = try {
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP))) }
        } catch (e: KeyPermanentlyInvalidatedException) {
            dropKey(); p.edit().clear().apply(); done(null); return
        } catch (_: Exception) { done(null); return }
        prompt(act, "Odomknúť poznámku", cipher) { c ->
            if (c == null) { done(null); return@prompt }
            try { done(String(c.doFinal(Base64.decode(ct, Base64.NO_WRAP)), Charsets.UTF_8)) } catch (_: Exception) { done(null) }
        }
    }
}
