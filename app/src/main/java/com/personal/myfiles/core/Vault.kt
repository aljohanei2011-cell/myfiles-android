package com.personal.myfiles.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted vault inside the app's private storage.
 * Each file is encrypted with AES-256-CTR using a random data key. That data key is itself
 * encrypted by a key held in the Android Keystore, so it never leaves the device in clear text.
 */
class Vault(private val ctx: Context) {
    data class Item(
        val id: String,
        val name: String,
        val size: Long,
        val addedAt: Long,
        val original: String,
    )

    private val dir = File(ctx.filesDir, "vault").apply { mkdirs() }
    private val indexFile = File(dir, "index.json")
    private val openDir get() = File(ctx.cacheDir, "vault_open")
    private val prefs = ctx.getSharedPreferences("vault", Context.MODE_PRIVATE)

    private val _items = MutableStateFlow(load())
    val items: StateFlow<List<Item>> = _items.asStateFlow()

    /** Whether the user has authenticated in this session. */
    var unlocked by mutableStateOf(false)

    private var stoppedAt = 0L

    private fun load(): List<Item> = runCatching {
        if (!indexFile.exists()) return@runCatching emptyList<Item>()
        val arr = JSONArray(indexFile.readText())
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Item(o.getString("id"), o.getString("name"), o.optLong("size"), o.optLong("at"), o.optString("original"))
        }.filter { File(dir, "${it.id}.bin").exists() }
    }.getOrDefault(emptyList())

    @Synchronized
    private fun save(list: List<Item>) {
        _items.value = list
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("id", it.id).put("name", it.name).put("size", it.size)
                .put("at", it.addedAt).put("original", it.original))
        }
        val tmp = File(dir, "index.json.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(indexFile)
    }

    /* ---------------- keys ---------------- */

    private fun keystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        kg.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return kg.generateKey()
    }

    @Volatile
    private var dataKey: SecretKey? = null

    @Synchronized
    private fun key(): SecretKey {
        dataKey?.let { return it }
        val wrapped = prefs.getString("dk", null)
        val k = if (wrapped == null) {
            val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, keystoreKey())
            val enc = c.doFinal(raw)
            prefs.edit().putString("dk", Base64.encodeToString(c.iv + enc, Base64.NO_WRAP)).commit()
            SecretKeySpec(raw, "AES")
        } else {
            val all = Base64.decode(wrapped, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, all.copyOfRange(0, 12)))
            SecretKeySpec(c.doFinal(all.copyOfRange(12, all.size)), "AES")
        }
        dataKey = k
        return k
    }

    private fun binOf(id: String) = File(dir, "$id.bin")

    private fun decrypting(id: String): InputStream {
        val fis = BufferedInputStream(FileInputStream(binOf(id)), 256 * 1024)
        val iv = ByteArray(16)
        var read = 0
        while (read < 16) {
            val n = fis.read(iv, read, 16 - read)
            if (n < 0) throw IOException("ملف تالف في الخزنة")
            read += n
        }
        val c = Cipher.getInstance("AES/CTR/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), IvParameterSpec(iv))
        return CipherInputStream(fis, c)
    }

    /* ---------------- operations ---------------- */

    /** Encrypts [src] into the vault. Does not delete the original. */
    suspend fun add(src: File, onBytes: (Long) -> Unit): Item = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val bin = binOf(id)
        val iv = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/CTR/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(), IvParameterSpec(iv))
        try {
            FileOutputStream(bin).use { fos ->
                fos.write(iv)
                CipherOutputStream(BufferedOutputStream(fos, 256 * 1024), c).use { out ->
                    BufferedInputStream(FileInputStream(src)).use { inp ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            onBytes(n.toLong())
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            bin.delete()
            throw e
        }
        val item = Item(id, src.name, src.length(), System.currentTimeMillis(), src.path)
        save(_items.value + item)
        item
    }

    /** Decrypts [item] to [target]. */
    suspend fun export(item: Item, target: File, onBytes: (Long) -> Unit) = withContext(Dispatchers.IO) {
        target.parentFile?.mkdirs()
        try {
            decrypting(item.id).use { inp ->
                BufferedOutputStream(FileOutputStream(target), 256 * 1024).use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = inp.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        onBytes(n.toLong())
                    }
                }
            }
        } catch (e: CancellationException) {
            target.delete()
            throw e
        }
    }

    /** Decrypts to a private cache file for viewing; removed again when the vault locks. */
    suspend fun openToCache(item: Item): File {
        val d = File(openDir, item.id).apply { mkdirs() }
        val f = File(d, item.name)
        if (!f.exists() || f.length() != item.size) export(item, f) {}
        return f
    }

    fun remove(item: Item) {
        binOf(item.id).delete()
        save(_items.value.filterNot { it.id == item.id })
    }

    fun rename(item: Item, newName: String) {
        save(_items.value.map { if (it.id == item.id) it.copy(name = newName) else it })
    }

    fun lock() {
        unlocked = false
        runCatching { openDir.deleteRecursively() }
    }

    fun onAppStopped() {
        stoppedAt = System.currentTimeMillis()
    }

    /** Locks again if the app was away for more than a minute. */
    fun onAppStarted() {
        if (stoppedAt > 0 && System.currentTimeMillis() - stoppedAt > 60_000) lock()
        stoppedAt = 0
    }

    val totalSize: Long get() = _items.value.sumOf { it.size }

    companion object {
        private const val ALIAS = "myfiles_vault_key"
    }
}
