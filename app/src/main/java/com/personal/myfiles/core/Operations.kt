package com.personal.myfiles.core

import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class Op(
    val id: Long,
    val title: String,
    val done: Long = 0,
    val total: Long = 0,
    val current: String = "",
    val finished: Boolean = false,
    val error: String? = null,
) {
    val fraction: Float get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
}

class OperationManager(
    private val ctx: Context,
    private val reg: FsRegistry,
    private val trash: TrashManager,
    private val vault: Vault,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _ops = MutableStateFlow<List<Op>>(emptyList())
    val ops: StateFlow<List<Op>> = _ops.asStateFlow()
    private val jobs = ConcurrentHashMap<Long, Job>()
    private val ids = AtomicLong(1)

    val messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 16)

    private fun update(id: Long, f: (Op) -> Op) = _ops.update { l -> l.map { if (it.id == id) f(it) else it } }

    inner class Reporter(private val id: Long) {
        var done = 0L
            private set
        private var last = 0L
        val scanned = mutableListOf<String>()

        fun total(t: Long) = update(id) { it.copy(total = t) }

        fun add(bytes: Long, name: String) {
            done += bytes
            val now = SystemClock.uptimeMillis()
            if (now - last > 200) {
                last = now
                val d = done
                update(id) { it.copy(done = d, current = name) }
            }
        }
    }

    private fun startService() {
        runCatching {
            ContextCompat.startForegroundService(ctx, Intent(ctx, OperationService::class.java))
        }
    }

    private fun launchOp(title: String, block: suspend (Reporter) -> String?): Long {
        val id = ids.getAndIncrement()
        _ops.update { it + Op(id, title) }
        startService()
        val job = scope.launch {
            val r = Reporter(id)
            try {
                val msg = block(r)
                update(id) { it.copy(finished = true, done = maxOf(it.done, it.total)) }
                msg?.let { messages.tryEmit(it) }
            } catch (e: CancellationException) {
                update(id) { it.copy(finished = true, error = "أُلغيت") }
                messages.tryEmit("أُلغيت العملية")
            } catch (e: Throwable) {
                update(id) { it.copy(finished = true, error = e.message ?: e.javaClass.simpleName) }
                messages.tryEmit("تعذّر: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                jobs.remove(id)
                if (r.scanned.isNotEmpty()) runCatching {
                    MediaScannerConnection.scanFile(ctx, r.scanned.take(500).toTypedArray(), null, null)
                }
                changes.tryEmit(Unit)
                scope.launch {
                    delay(3500)
                    _ops.update { l -> l.filterNot { it.id == id } }
                }
            }
        }
        jobs[id] = job
        return id
    }

    fun cancel(id: Long) {
        jobs[id]?.cancel()
    }

    /* ---------------- helpers ---------------- */

    private suspend fun totalSize(fs: VirtualFs, e: FileEntry): Long {
        val f = e.file
        if (f != null) return if (f.isDirectory) f.walkTopDown().filter { it.isFile }.sumOf { it.length() } else f.length()
        if (!e.isDir) return e.size
        return fs.list(e.location.path).sumOf { totalSize(fs, it) }
    }

    private suspend fun uniqueTarget(fs: VirtualFs, dir: String, name: String): String {
        var target = joinPath(dir, name)
        if (!fs.exists(target)) return target
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var n = 1
        while (true) {
            val candidate = if (ext.isEmpty() || base.isEmpty()) "$name ($n)" else "$base ($n).$ext"
            target = joinPath(dir, candidate)
            if (!fs.exists(target)) return target
            n++
        }
    }

    private suspend fun copyStream(sfs: VirtualFs, sp: String, dfs: VirtualFs, dp: String, name: String, r: Reporter) {
        try {
            sfs.openInput(sp).use { input ->
                dfs.openOutput(dp).use { output ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        r.add(n.toLong(), name)
                    }
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { runCatching { dfs.delete(dp) } }
            throw e
        }
    }

    private suspend fun copyEntry(sfs: VirtualFs, src: FileEntry, dfs: VirtualFs, dp: String, r: Reporter) {
        currentCoroutineContext().ensureActive()
        if (src.isDir) {
            dfs.mkdir(dp)
            for (ch in sfs.list(src.location.path)) copyEntry(sfs, ch, dfs, joinPath(dp, ch.name), r)
        } else {
            copyStream(sfs, src.location.path, dfs, dp, src.name, r)
            if (src.isLocal && dfs is LocalFs) runCatching { File(dp).setLastModified(src.modified) }
        }
    }

    /* ---------------- public operations ---------------- */

    fun copy(sources: List<FileEntry>, dest: Location, move: Boolean): Long {
        val title = (if (move) "نقل " else "نسخ ") + if (sources.size == 1) sources[0].name else "${sources.size} عناصر"
        return launchOp(title) { r ->
            val dfs = reg.fs(dest)
            for (s in sources) {
                val sl = s.location
                if (sl is Location.Local && dest is Location.Local &&
                    (dest.path == sl.path || dest.path.startsWith(sl.path + "/"))
                ) throw IOException("لا يمكن نسخ مجلد داخل نفسه")
            }
            var total = 0L
            for (s in sources) total += totalSize(reg.fs(s.location), s)
            r.total(total)
            for (s in sources) {
                currentCoroutineContext().ensureActive()
                val sfs = reg.fs(s.location)
                val sl = s.location
                if (move && sl is Location.Local && dest is Location.Local && parentPath(sl.path) == dest.path) continue
                val target = uniqueTarget(dfs, dest.path, s.name)
                if (move && sl is Location.Local && dest is Location.Local &&
                    Storage.volumeRootOf(sl.path) == Storage.volumeRootOf(dest.path) &&
                    File(sl.path).renameTo(File(target))
                ) {
                    r.add(totalSize(dfs, s.copy(location = Location.Local(target))), s.name)
                    r.scanned += sl.path
                    r.scanned += target
                    continue
                }
                copyEntry(sfs, s, dfs, target, r)
                if (dest is Location.Local) r.scanned += target
                if (move) {
                    sfs.delete(sl.path)
                    if (sl is Location.Local) r.scanned += sl.path
                }
            }
            if (move) "تم النقل" else "تم النسخ"
        }
    }

    fun delete(entries: List<FileEntry>, toTrash: Boolean): Long {
        val title = "حذف " + if (entries.size == 1) entries[0].name else "${entries.size} عناصر"
        return launchOp(title) { r ->
            r.total(entries.size.toLong())
            for (e in entries) {
                currentCoroutineContext().ensureActive()
                val f = e.file
                if (toTrash && f != null) trash.moveToTrash(f) else reg.fs(e.location).delete(e.location.path)
                if (f != null) r.scanned += f.path
                r.add(1, e.name)
            }
            if (toTrash) "نُقلت إلى المهملات" else "تم الحذف نهائيًا"
        }
    }

    fun compress(entries: List<FileEntry>, destDir: String, zipName: String, password: CharArray? = null): Long =
        launchOp((if (password != null && password.isNotEmpty()) "ضغط محمي " else "ضغط ") + zipName) { r ->
            val files = entries.mapNotNull { it.file }
            val base = zipName.removeSuffix(".zip").removeSuffix(".ZIP")
            var target = File(destDir, "$base.zip")
            var n = 1
            while (target.exists()) {
                target = File(destDir, "$base ($n).zip"); n++
            }
            r.total(files.sumOf { f -> if (f.isDirectory) f.walkTopDown().filter { it.isFile }.sumOf { it.length() } else f.length() })
            try {
                Archives.createZip(target, files, password) { b, name -> r.add(b, name) }
            } catch (e: Throwable) {
                withContext(NonCancellable) { target.delete() }
                throw e
            }
            r.scanned += target.path
            "تم إنشاء ${target.name}"
        }

    fun extract(archive: File, destDir: File, password: CharArray? = null): Long = launchOp("فك ضغط ${archive.name}") { r ->
        r.total(Archives.totalSize(archive, password))
        val existed = destDir.exists()
        try {
            Archives.extract(archive, destDir, password) { b, name -> r.add(b, name) }
        } catch (e: Throwable) {
            if (!existed) withContext(NonCancellable) { destDir.deleteRecursively() }
            throw e
        }
        r.scanned += destDir.walkTopDown().take(500).map { it.path }.toList()
        "تم فك الضغط إلى ${destDir.name}"
    }

    /* ---------------- vault ---------------- */

    fun moveToVault(entries: List<FileEntry>): Long = launchOp("نقل إلى الخزنة") { r ->
        val roots = entries.mapNotNull { it.file }
        val files = roots.flatMap { if (it.isDirectory) it.walkTopDown().filter { f -> f.isFile }.toList() else listOf(it) }
        r.total(files.sumOf { it.length() })
        for (f in files) {
            currentCoroutineContext().ensureActive()
            vault.add(f) { b -> r.add(b, f.name) }
            if (!f.delete()) throw IOException("شُفّر ${f.name} لكن تعذّر حذف الأصل")
            r.scanned += f.path
        }
        roots.filter { it.isDirectory }.forEach { d ->
            if (d.walkTopDown().none { it.isFile }) d.deleteRecursively()
        }
        "نُقل ${files.size} ملف إلى الخزنة"
    }

    fun exportFromVault(items: List<Vault.Item>, destDir: File?, removeAfter: Boolean): Long =
        launchOp(if (removeAfter) "استعادة من الخزنة" else "حفظ نسخة من الخزنة") { r ->
            r.total(items.sumOf { it.size })
            for (item in items) {
                currentCoroutineContext().ensureActive()
                val dir = destDir ?: (File(item.original).parentFile ?: File(Storage.primaryPath, "Download"))
                dir.mkdirs()
                val target = uniqueTarget(reg.local, dir.path, item.name)
                vault.export(item, File(target)) { b -> r.add(b, item.name) }
                if (removeAfter) vault.remove(item)
                r.scanned += target
            }
            if (removeAfter) "استُعيدت الملفات" else "حُفظت نسخة"
        }

    /** Download a remote file to the cache so it can be opened locally. */
    fun fetch(entry: FileEntry, onDone: (File) -> Unit): Long = launchOp("تنزيل ${entry.name}") { r ->
        val dir = File(ctx.cacheDir, "remote").apply { mkdirs() }
        val out = File(dir, entry.name)
        r.total(entry.size)
        copyStream(reg.fs(entry.location), entry.location.path, reg.local, out.path, entry.name, r)
        withContext(Dispatchers.Main) { onDone(out) }
        null
    }
}

class AppContainer(context: Context) {
    val settings = AppSettings(context)
    val connections = ConnectionStore(context)
    val registry = FsRegistry(connections)
    val trash = TrashManager(context)
    val vault = Vault(context)
    val ops = OperationManager(context, registry, trash, vault)
}
