package com.personal.myfiles.core

import com.github.junrar.Archive
import com.github.junrar.exception.UnsupportedRarV5Exception
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.CoroutineContext

object Archives {
    enum class Kind(val label: String) {
        ZIP("ZIP"), SEVENZ("7z"), RAR("RAR"), TAR("TAR"), TAR_GZ("TAR.GZ"), TAR_BZ2("TAR.BZ2"), TAR_XZ("TAR.XZ"),
        GZ("GZ"), BZ2("BZ2"), XZ("XZ")
    }

    data class Entry(val name: String, val size: Long, val isDir: Boolean)

    class PasswordNeeded : IOException("الملف محمي بكلمة مرور، أدخلها ثم أعد المحاولة")
    class WrongPassword : IOException("كلمة المرور غير صحيحة")

    fun kind(f: File): Kind? {
        val n = f.name.lowercase()
        return when {
            n.endsWith(".zip") -> Kind.ZIP
            n.endsWith(".7z") -> Kind.SEVENZ
            n.endsWith(".rar") -> Kind.RAR
            n.endsWith(".tar") -> Kind.TAR
            n.endsWith(".tar.gz") || n.endsWith(".tgz") -> Kind.TAR_GZ
            n.endsWith(".tar.bz2") || n.endsWith(".tbz2") -> Kind.TAR_BZ2
            n.endsWith(".tar.xz") || n.endsWith(".txz") -> Kind.TAR_XZ
            n.endsWith(".gz") -> Kind.GZ
            n.endsWith(".bz2") -> Kind.BZ2
            n.endsWith(".xz") -> Kind.XZ
            else -> null
        }
    }

    fun isSupported(f: File) = kind(f) != null

    private fun pw(p: CharArray?): CharArray? = p?.takeIf { it.isNotEmpty() }

    private fun mapError(e: Throwable, password: CharArray?): Throwable = when {
        e is PasswordNeeded || e is WrongPassword -> e
        e is PasswordRequiredException -> if (pw(password) == null) PasswordNeeded() else WrongPassword()
        e is UnsupportedRarV5Exception -> IOException("صيغة RAR5 غير مدعومة؛ افتح الملف بتطبيق آخر")
        e is ZipException && e.type == ZipException.Type.WRONG_PASSWORD -> if (pw(password) == null) PasswordNeeded() else WrongPassword()
        e is ZipException && (e.message ?: "").contains("password", true) -> if (pw(password) == null) PasswordNeeded() else WrongPassword()
        e.message?.contains("crypt", true) == true -> if (pw(password) == null) PasswordNeeded() else WrongPassword()
        else -> e
    }

    /** Whether the archive's content is password protected. */
    suspend fun isEncrypted(f: File): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            when (kind(f)) {
                Kind.ZIP -> ZipFile(f).use { it.isEncrypted }
                Kind.RAR -> Archive(f).use { it.isEncrypted }
                Kind.SEVENZ -> try {
                    @Suppress("DEPRECATION")
                    SevenZFile(f).use { z ->
                        var e = z.nextEntry
                        while (e != null && (e.isDirectory || !e.hasStream())) e = z.nextEntry
                        if (e != null) z.read(ByteArray(1))
                    }
                    false
                } catch (e: PasswordRequiredException) {
                    true
                }
                else -> false
            }
        }.getOrDefault(false)
    }

    /** Lists the archive's entries (at most [limit]). */
    suspend fun list(f: File, password: CharArray?, limit: Int = 2000): List<Entry> = withContext(Dispatchers.IO) {
        val out = ArrayList<Entry>()
        try {
            when (val k = kind(f) ?: throw IOException("صيغة غير مدعومة")) {
                Kind.ZIP -> ZipFile(f, pw(password)).use { z ->
                    for (h in z.fileHeaders) {
                        if (out.size >= limit) break
                        out += Entry(h.fileName, h.uncompressedSize, h.isDirectory)
                    }
                }
                Kind.SEVENZ -> openSeven(f, password).use { z ->
                    var e = z.nextEntry
                    while (e != null && out.size < limit) {
                        out += Entry(e.name, if (e.hasStream()) e.size else 0L, e.isDirectory)
                        e = z.nextEntry
                    }
                }
                Kind.RAR -> Archive(f).use { a ->
                    for (h in a.fileHeaders) {
                        if (out.size >= limit) break
                        out += Entry(h.fileName.replace('\\', '/'), h.fullUnpackSize, h.isDirectory)
                    }
                }
                Kind.TAR, Kind.TAR_GZ, Kind.TAR_BZ2, Kind.TAR_XZ -> TarArchiveInputStream(decompress(k, f)).use { t ->
                    var e = t.nextEntry
                    while (e != null && out.size < limit) {
                        out += Entry(e.name, e.size, e.isDirectory)
                        e = t.nextEntry
                    }
                }
                Kind.GZ, Kind.BZ2, Kind.XZ -> out += Entry(f.name.substringBeforeLast('.'), -1L, false)
            }
        } catch (e: Throwable) {
            throw mapError(e, password)
        }
        out
    }

    @Suppress("DEPRECATION")
    private fun openSeven(f: File, password: CharArray?): SevenZFile =
        pw(password)?.let { SevenZFile(f, it) } ?: SevenZFile(f)

    private fun decompress(k: Kind, f: File): InputStream {
        val raw = BufferedInputStream(FileInputStream(f), 256 * 1024)
        return when (k) {
            Kind.TAR_GZ, Kind.GZ -> GzipCompressorInputStream(raw, true)
            Kind.TAR_BZ2, Kind.BZ2 -> BZip2CompressorInputStream(raw, true)
            Kind.TAR_XZ, Kind.XZ -> XZCompressorInputStream(raw, true)
            else -> raw
        }
    }

    private fun safeTarget(dest: File, name: String): File? {
        val out = File(dest, name)
        val base = dest.canonicalPath
        val path = out.canonicalPath
        return if (path == base || path.startsWith(base + File.separator)) out else null
    }

    private class Counting(
        out: OutputStream,
        private val ctx: CoroutineContext,
        private val onBytes: (Long) -> Unit,
    ) : java.io.FilterOutputStream(out) {
        override fun write(b: ByteArray, off: Int, len: Int) {
            ctx.ensureActive()
            out.write(b, off, len)
            onBytes(len.toLong())
        }

        override fun write(b: Int) {
            out.write(b)
            onBytes(1)
        }
    }

    private suspend fun pipe(input: InputStream, target: File, onBytes: (Long, String) -> Unit) {
        target.parentFile?.mkdirs()
        val buf = ByteArray(128 * 1024)
        BufferedOutputStream(FileOutputStream(target)).use { os ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buf)
                if (n < 0) break
                os.write(buf, 0, n)
                onBytes(n.toLong(), target.name)
            }
        }
    }

    /** Extracts [f] into [dest]. Reports written bytes through [onBytes]. */
    suspend fun extract(f: File, dest: File, password: CharArray?, onBytes: (Long, String) -> Unit) = withContext(Dispatchers.IO) {
        dest.mkdirs()
        try {
            when (val k = kind(f) ?: throw IOException("صيغة غير مدعومة")) {
                Kind.ZIP -> ZipFile(f, pw(password)).use { z ->
                    if (z.isEncrypted && pw(password) == null) throw PasswordNeeded()
                    for (h in z.fileHeaders) {
                        currentCoroutineContext().ensureActive()
                        val out = safeTarget(dest, h.fileName) ?: continue
                        if (h.isDirectory) { out.mkdirs(); continue }
                        z.getInputStream(h).use { pipe(it, out, onBytes) }
                        if (h.lastModifiedTimeEpoch > 0) out.setLastModified(h.lastModifiedTimeEpoch)
                    }
                }
                Kind.SEVENZ -> openSeven(f, password).use { z ->
                    var e = z.nextEntry
                    val buf = ByteArray(128 * 1024)
                    while (e != null) {
                        currentCoroutineContext().ensureActive()
                        val out = safeTarget(dest, e.name)
                        if (out != null) {
                            if (e.isDirectory) out.mkdirs()
                            else {
                                out.parentFile?.mkdirs()
                                BufferedOutputStream(FileOutputStream(out)).use { os ->
                                    if (e.hasStream()) while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val n = z.read(buf)
                                        if (n < 0) break
                                        os.write(buf, 0, n)
                                        onBytes(n.toLong(), out.name)
                                    }
                                }
                                if (e.hasLastModifiedDate) runCatching { out.setLastModified(e.lastModifiedDate.time) }
                            }
                        }
                        e = z.nextEntry
                    }
                }
                Kind.RAR -> Archive(f).use { a ->
                    if (a.isEncrypted) throw IOException("ملفات RAR المحمية بكلمة مرور غير مدعومة؛ افتحه بتطبيق آخر")
                    val ctx = currentCoroutineContext()
                    for (h in a.fileHeaders) {
                        ctx.ensureActive()
                        val out = safeTarget(dest, h.fileName.replace('\\', '/')) ?: continue
                        if (h.isDirectory) { out.mkdirs(); continue }
                        out.parentFile?.mkdirs()
                        Counting(BufferedOutputStream(FileOutputStream(out)), ctx) { onBytes(it, out.name) }.use { a.extractFile(h, it) }
                    }
                }
                Kind.TAR, Kind.TAR_GZ, Kind.TAR_BZ2, Kind.TAR_XZ -> TarArchiveInputStream(decompress(k, f)).use { t ->
                    var e = t.nextEntry
                    while (e != null) {
                        currentCoroutineContext().ensureActive()
                        val out = safeTarget(dest, e.name)
                        if (out != null) {
                            if (e.isDirectory) out.mkdirs()
                            else if (e.isFile) {
                                pipe(t, out, onBytes)
                                runCatching { out.setLastModified(e.modTime.time) }
                            }
                        }
                        e = t.nextEntry
                    }
                }
                Kind.GZ, Kind.BZ2, Kind.XZ -> decompress(k, f).use { s ->
                    pipe(s, File(dest, f.name.substringBeforeLast('.')), onBytes)
                }
            }
        } catch (e: Throwable) {
            throw mapError(e, password)
        }
    }

    /** Total uncompressed size, or the archive size when unknown. */
    suspend fun totalSize(f: File, password: CharArray?): Long = runCatching {
        list(f, password, Int.MAX_VALUE).sumOf { maxOf(0L, it.size) }
    }.getOrDefault(0L).takeIf { it > 0 } ?: f.length()

    /** Creates a ZIP (optionally AES-256 encrypted) from [sources]. */
    suspend fun createZip(target: File, sources: List<File>, password: CharArray?, onBytes: (Long, String) -> Unit) =
        withContext(Dispatchers.IO) {
            val pass = pw(password)
            val buf = ByteArray(128 * 1024)
            ZipOutputStream(BufferedOutputStream(FileOutputStream(target)), pass).use { zos ->
                for (root in sources) {
                    val base = root.parentFile ?: root
                    for (f in root.walkTopDown()) {
                        currentCoroutineContext().ensureActive()
                        if (!f.isFile) continue
                        val params = ZipParameters().apply {
                            fileNameInZip = f.relativeTo(base).path.replace('\\', '/')
                            lastModifiedFileTime = f.lastModified()
                            if (pass != null) {
                                isEncryptFiles = true
                                encryptionMethod = EncryptionMethod.AES
                                aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                            }
                        }
                        zos.putNextEntry(params)
                        BufferedInputStream(FileInputStream(f)).use { inp ->
                            while (true) {
                                val n = inp.read(buf)
                                if (n < 0) break
                                zos.write(buf, 0, n)
                                onBytes(n.toLong(), f.name)
                            }
                        }
                        zos.closeEntry()
                    }
                }
            }
        }
}
