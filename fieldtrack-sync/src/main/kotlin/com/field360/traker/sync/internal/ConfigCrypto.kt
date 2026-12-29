package com.field360.traker.sync.internal

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Seals the saved sync config (SYNC-MODULE.md §3.2b).
 *
 * An interface only because `AndroidKeyStore` does not exist on the JVM, and what
 * [SyncConfigStore] does around the crypto is the part worth testing there.
 *
 * Neither implementation nor caller may throw: this runs in a background process nobody is
 * watching. Every failure is a `null`, and the caller then behaves as if nothing was saved.
 */
internal interface ConfigCrypto {
    fun seal(plain: String): String?
    fun open(blob: String): String?

    /** Destroys the key, which makes every blob ever sealed with it unreadable. */
    fun destroyKey()
}

/**
 * AES-GCM with a key held in `AndroidKeyStore`.
 *
 * The blob contains `headers`, which is where the bearer token is, so it is never written
 * as-is. The key material never enters the app process and is not extractable. There is no
 * `setUserAuthenticationRequired`, because the process that reads this back runs with the
 * device locked. Keystore keys are excluded from Auto Backup, so a ciphertext restored onto
 * another device is inert and [open] answers `null`.
 */
internal class KeystoreConfigCrypto(private val alias: String = KEY_ALIAS) : ConfigCrypto {

    override fun seal(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyOrCreate())
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + SEPARATOR +
            Base64.encodeToString(ciphertext, Base64.NO_WRAP)
    }.getOrNull()

    override fun open(blob: String): String? = runCatching {
        val parts = blob.split(SEPARATOR, limit = 2)
        check(parts.size == 2) { "malformed blob" }
        val key = existingKey() ?: error("no key")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            key,
            GCMParameterSpec(TAG_BITS, Base64.decode(parts[0], Base64.NO_WRAP)),
        )
        String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
    }.getOrNull()

    override fun destroyKey() {
        runCatching { keyStore().deleteEntry(alias) }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun existingKey(): SecretKey? =
        (keyStore().getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey

    private fun keyOrCreate(): SecretKey = existingKey() ?: KeyGenerator
        .getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        .apply {
            init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(KEY_BITS)
                    .build(),
            )
        }
        .generateKey()

    private companion object {
        const val KEY_ALIAS = "fieldtrack-sync-config"
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BITS = 256
        const val TAG_BITS = 128
        const val SEPARATOR = ":"
    }
}
