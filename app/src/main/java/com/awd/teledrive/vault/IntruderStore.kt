package com.awd.teledrive.vault

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

data class IntruderShot(val file: File, val takenAt: Long)

/**
 * Pictures taken after wrong passwords. The vault is locked at that moment, so the pictures are
 * encrypted with a key of the phone's hardware key store (no password needed to save them) and are
 * shown only after the vault is unlocked.
 */
@Singleton
class IntruderStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val localStore: VaultLocalStore
) {
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun dir(slot: String) = File(localStore.dir(slot), "intruder").also { it.mkdirs() }

    fun save(slot: String, jpeg: ByteArray, now: Long = System.currentTimeMillis()) {
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val out = cipher.iv + cipher.doFinal(jpeg)
            File(dir(slot), "$now.enc").writeBytes(out)
            // Keep the newest 30 pictures.
            list(slot).drop(30).forEach { it.file.delete() }
        } catch (_: Exception) {
        }
    }

    fun list(slot: String): List<IntruderShot> =
        (dir(slot).listFiles() ?: emptyArray())
            .filter { it.isFile && it.name.endsWith(".enc") }
            .mapNotNull { f -> f.name.removeSuffix(".enc").toLongOrNull()?.let { IntruderShot(f, it) } }
            .sortedByDescending { it.takenAt }

    fun load(shot: IntruderShot): ByteArray? = try {
        val bytes = shot.file.readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        cipher.doFinal(bytes, 12, bytes.size - 12)
    } catch (_: Exception) {
        null
    }

    fun delete(shot: IntruderShot) {
        shot.file.delete()
    }

    fun clear(slot: String) {
        list(slot).forEach { it.file.delete() }
    }

    private companion object {
        const val ALIAS = "teledrive_vault_intruder_v1"
    }
}
