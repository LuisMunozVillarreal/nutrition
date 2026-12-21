package com.nutrition.healthsync.daily

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.nutrition.healthsync.auth.BrowserSignIn
import com.nutrition.healthsync.network.HealthSyncJson
import com.nutrition.healthsync.storage.Pairing
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
internal data class AccountDiary(val origin: String, val queue: DiaryQueue)

/** An unverified login cannot open an archive, even on the same server. Only
 * a snapshot for that exact origin and account may restore its pending edits. */
@Serializable
internal data class DiaryCache(
    val accounts: List<AccountDiary> = emptyList(),
    val grants: Set<String> = emptySet(),
    val blocked: Boolean = false,
) {
    // Retain rejected and disconnecting grants solely to identify the right
    // archive for disconnect, including a retry after a failed revocation.
    fun bound(pairing: Pairing?): DiaryQueue? {
        val token = pairing?.refreshToken ?: return null
        if (token.isBlank() || BrowserSignIn.challenge(token) !in grants) return null
        return accounts.firstOrNull()?.takeIf { it.origin == pairing.baseUrl }?.queue
    }

    fun current(pairing: Pairing?) = if (blocked || pairing?.signInRequired != false) null else bound(pairing)

    // A different, unverified grant can still request its own snapshot.
    fun blocksRefresh(pairing: Pairing) = blocked && bound(pairing) != null

    fun needsVerification(pairing: Pairing) = pairing.refreshToken != null &&
        accounts.any { it.origin == pairing.baseUrl } && bound(pairing) == null

    fun update(queue: DiaryQueue) = copy(accounts = listOf(accounts.first().copy(queue = queue)) + accounts.drop(1))

    fun bind(pairing: Pairing, snapshot: Snapshot, forDisconnect: Boolean = false): DiaryCache {
        val (matching, others) = accounts.partition {
            it.origin == pairing.baseUrl && it.queue.base.account == snapshot.account
        }
        check(matching.size <= 1) { "Cannot identify a unique diary archive." }
        val previous = matching.singleOrNull()?.queue
        // Remember the verified owner for a retry even if revocation succeeds
        // but the wipe fails. Never expose, merge or schedule this queue.
        val queue = if (forDisconnect) previous ?: DiaryQueue(Snapshot(account = snapshot.account))
            else previous?.merge(snapshot) ?: DiaryQueue(snapshot)
        return DiaryCache(
            listOf(AccountDiary(pairing.baseUrl, queue)) + others,
            setOf(BrowserSignIn.challenge(checkNotNull(pairing.refreshToken))),
            blocked = forDisconnect,
        )
    }
}

/** One authenticated commit for the base, pending requests, receipts and conflicts.
 * Callers hold LOCK for read/modify/write, never across network operations. */
internal class DiaryDisk(context: Context) {
    private val file = File(context.noBackupFilesDir, "diary-v1")
    private val temporary = File(context.noBackupFilesDir, "diary-v1.tmp")
    private val json = HealthSyncJson.codec

    fun read(): DiaryCache {
        if (Files.notExists(file.toPath())) return DiaryCache()
        val bytes = file.readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        return json.decodeFromString(cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString())
    }

    fun write(cache: DiaryCache) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        check(cipher.iv.size == 12)
        val ciphertext = cipher.doFinal(json.encodeToString(cache).encodeToByteArray())
        temporary.outputStream().use { out ->
            out.write(cipher.iv)
            out.write(ciphertext)
            out.fd.sync()
        }
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    fun forget(pairing: Pairing?) {
        if (pairing?.refreshToken == null) return
        val cache = read()
        check(!cache.needsVerification(pairing)) { "Verify the diary account before disconnecting." }
        if (cache.bound(pairing) == null) return
        val retained = cache.accounts.drop(1)
        if (retained.isEmpty()) {
            Files.deleteIfExists(temporary.toPath())
            Files.deleteIfExists(file.toPath())
        } else {
            write(DiaryCache(accounts = retained))
        }
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(Files.notExists(file.toPath())) { "The diary encryption key is unavailable." }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build())
        return generator.generateKey()
    }

    companion object {
        private const val ALIAS = "nutrition_diary_v1"
        val LOCK = Any()

        // Keep both fingerprints across the crash window between the server
        // rotating a grant and SecurePairingStore committing its replacement.
        fun rotating(context: Context, pairing: Pairing, replacement: String) = synchronized(LOCK) {
            val disk = DiaryDisk(context)
            val cache = disk.read()
            if (cache.bound(pairing) != null) {
                disk.write(cache.copy(grants = setOf(
                    BrowserSignIn.challenge(checkNotNull(pairing.refreshToken)),
                    BrowserSignIn.challenge(replacement),
                )))
            }
        }
    }
}
