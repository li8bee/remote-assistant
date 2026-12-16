package com.codex.screenshare

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Only the encrypted subscription body is persisted. Bind it to the exact private URL. */
internal class VpnCache(private val file: File, subscription: String, private val key: () -> SecretKey) {
    private val binding = MessageDigest.getInstance("SHA-256").digest(subscription.toByteArray())

    fun read(): VpnProfiles.Catalog? {
        if (!file.isFile) return null
        require(file.length() in 29L..(8L * 1024 * 1024 + 28))
        val bytes = file.readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(binding)
        val content = String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
        return VpnProfiles.read(content).takeIf { it.nodes.isNotEmpty() }
    }

    fun save(content: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(binding)
        val nonce = cipher.iv
        check(nonce.size == 12)
        val encrypted = cipher.doFinal(content.toByteArray())
        val temp = File.createTempFile("vpn-", ".tmp", file.parentFile)
        try {
            temp.outputStream().use {
                it.write(nonce)
                it.write(encrypted)
                it.fd.sync()
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    companion object {
        private const val ALIAS = "screen-share.subscription.v1"

        fun forApp(context: Context) = VpnCache(
            File(context.noBackupFilesDir, "profiles.gcm"), BuildConfig.VPN_SUBSCRIPTION
        ) {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            store.getKey(ALIAS, null) as? SecretKey ?: run {
                val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                val purposes = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                generator.init(KeyGenParameterSpec.Builder(ALIAS, purposes)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).build())
                generator.generateKey()
            }
        }
    }
}
