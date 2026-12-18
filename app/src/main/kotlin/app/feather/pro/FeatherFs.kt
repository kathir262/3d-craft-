package app.feather.pro

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

class FeatherFs(rootDir: File) {

    class FsException(message: String, val status: Int = 400) : Exception(message)

    class Header(val created: Long, val modified: Long, val title: String, val fixedLen: Int, val zipOffset: Int)

    class Blob(val bytes: ByteArray, val title: String?)

    private val root: File = rootDir.apply { mkdirs() }.canonicalFile

    // .feather layout: "FTHR", u32 version, u32 fixedLen (=28), u32 created, u32 modified,
    // u32 meta, u32 thumbnailSize, then at fixedLen: u32 titleLen, title (UTF-8), then a ZIP.
    fun parseHeader(b: ByteArray): Header? {
        if (b.size < 32) return null
        if (b[0] != 'F'.code.toByte() || b[1] != 'T'.code.toByte() || b[2] != 'H'.code.toByte() || b[3] != 'R'.code.toByte()) return null
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        val fixed = bb.getInt(8)
        if (fixed < 20 || fixed + 4 > b.size) return null
        val titleLen = bb.getInt(fixed)
        if (titleLen < 0 || fixed + 4 + titleLen > b.size) return null
        return Header(
            created = bb.getInt(12).toLong() and 0xFFFFFFFFL,
            modified = bb.getInt(16).toLong() and 0xFFFFFFFFL,
            title = String(b, fixed + 4, titleLen, Charsets.UTF_8),
            fixedLen = fixed,
            zipOffset = fixed + 4 + titleLen
        )
    }

    private fun readHead(f: File): ByteArray = RandomAccessFile(f, "r").use { raf ->
        val buf = ByteArray(minOf(raf.length(), 65536L).toInt())
        raf.readFully(buf)
        buf
    }

    fun resolve(rel: String): File {
        if (rel.startsWith("@")) throw FsException("Unsupported path", 404)
        val f = File(root, rel.trimStart('/')).canonicalFile
        if (f != root && !f.path.startsWith(root.path + File.separator)) throw FsException("Invalid path", 403)
        return f
    }

    private fun relOf(f: File): String {
        val p = f.path.removePrefix(root.path).replace(File.separatorChar, '/')
        return if (p.isEmpty()) "/" else p
    }

    private fun parentRel(f: File): String = f.parentFile?.let { relOf(it) } ?: "/"

    private fun fileEntry(f: File): JSONObject {
        val h = try { parseHeader(readHead(f)) } catch (_: Exception) { null }
        val modified = f.lastModified() / 1000
        return JSONObject()
            .put("relpath", parentRel(f))
            .put("name", f.name)
            .put("title", h?.title ?: f.nameWithoutExtension)
            .put("created", h?.created ?: modified)
            .put("modified", modified)
            .put("size", f.length())
    }

    private fun dirEntry(f: File): JSONObject {
        val modified = f.lastModified() / 1000
        return JSONObject()
            .put("relpath", parentRel(f))
            .put("name", f.name)
            .put("created", modified)
            .put("modified", modified)
    }

    private fun visible(f: File) = !f.name.startsWith(".") && !f.name.endsWith(".tmp")

    fun ls(path: String, all: Boolean, simple: Boolean): JSONObject {
        val d = resolve(path)
        if (!d.isDirectory) throw FsException("Not found", 404)
        val children = (d.listFiles() ?: emptyArray()).filter(::visible)
        val dirs = children.filter { it.isDirectory }
        val files = children.filter { it.isFile && (all || it.name.endsWith(".feather")) }
        return if (simple) {
            JSONObject()
                .put("dirs", JSONArray(dirs.map { it.name }))
                .put("files", JSONArray(files.map { it.name }))
        } else {
            JSONObject()
                .put("dirs", JSONArray(dirs.map(::dirEntry)))
                .put("files", JSONArray(files.map(::fileEntry)))
        }
    }

    fun head(path: String): JSONObject {
        val f = resolve(path)
        if (!f.isFile) throw FsException("Not found", 404)
        return JSONObject().put("file", fileEntry(f))
    }

    fun read(path: String): Blob {
        val f = resolve(path)
        if (!f.isFile) throw FsException("Not found", 404)
        val bytes = f.readBytes()
        return Blob(bytes, parseHeader(bytes)?.title)
    }

    fun thumbnail(path: String): ByteArray {
        val f = resolve(path)
        if (!f.isFile) throw FsException("Not found", 404)
        val bytes = f.readBytes()
        val h = parseHeader(bytes) ?: throw FsException("Not found", 404)
        ZipInputStream(ByteArrayInputStream(bytes, h.zipOffset, bytes.size - h.zipOffset)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "thumbnail.png") return zip.readBytes()
            }
        }
        throw FsException("Not found", 404)
    }

    fun stats(path: String): JSONObject {
        val d = resolve(path)
        var notes = 0
        var folders = 0
        var capacity = 0L
        d.walkTopDown().filter { it != d && visible(it) }.forEach {
            if (it.isDirectory) folders++ else {
                capacity += it.length()
                if (it.name.endsWith(".feather")) notes++
            }
        }
        return JSONObject().put("note", notes).put("folder", folders).put("capacity", capacity)
    }

    fun write(path: String, bytes: ByteArray): String {
        val f = resolve(path)
        if (f == root || f.isDirectory) throw FsException("Invalid path")
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) {
            f.delete()
            if (!tmp.renameTo(f)) throw FsException("Write failed", 500)
        }
        return relOf(f)
    }

    fun mkdir(path: String, name: String) {
        if (name.isEmpty() || name.contains('/') || name.contains('\\') || name.startsWith(".")) throw FsException("Invalid name")
        val d = File(resolve(path), name)
        if (d.exists()) throw FsException("Already exists", 409)
        if (!d.mkdirs()) throw FsException("Create failed", 500)
    }

    fun rm(path: String) {
        val f = resolve(path)
        if (f == root) throw FsException("Invalid path", 403)
        if (!f.exists()) throw FsException("Not found", 404)
        if (!f.deleteRecursively()) throw FsException("Delete failed", 500)
    }

    // dst is either an existing directory (move/copy into it) or the full target path.
    private fun target(src: File, dstPath: String): File {
        val dst = resolve(dstPath)
        val t = if (dst.isDirectory) File(dst, src.name) else dst
        if (t.exists()) throw FsException("Already exists", 409)
        t.parentFile?.mkdirs()
        return t
    }

    fun mv(srcPath: String, dstPath: String) {
        val src = resolve(srcPath)
        if (src == root || !src.exists()) throw FsException("Not found", 404)
        val t = target(src, dstPath)
        if (t.path.startsWith(src.path + File.separator)) throw FsException("Invalid destination")
        if (!src.renameTo(t)) throw FsException("Move failed", 500)
    }

    fun cp(srcPath: String, dstPath: String) {
        val src = resolve(srcPath)
        if (src == root || !src.exists()) throw FsException("Not found", 404)
        val t = target(src, dstPath)
        if (t.path.startsWith(src.path + File.separator)) throw FsException("Invalid destination")
        if (!src.copyRecursively(t, overwrite = false)) throw FsException("Copy failed", 500)
    }

    // Zip entry name (relative, no leading slash) -> backing file, for the given files and folders.
    fun exportEntries(filePaths: List<String>, dirPaths: List<String>): List<Pair<String, File>> {
        val out = LinkedHashMap<String, File>()
        fun add(f: File) {
            if (f.isFile && visible(f)) out[relOf(f).trimStart('/')] = f
        }
        filePaths.forEach { add(resolve(it)) }
        dirPaths.forEach { p ->
            val d = resolve(p)
            if (!d.isDirectory) throw FsException("Not found", 404)
            d.walkTopDown().filter { it.isFile && visible(it) }.forEach(::add)
        }
        return out.map { it.key to it.value }
    }

    fun importFile(dirPath: String, name: String, bytes: ByteArray): String {
        val dir = resolve(dirPath)
        if (dir.exists() && !dir.isDirectory) throw FsException("Invalid destination")
        val safe = name.substringAfterLast('/').substringAfterLast('\\')
        if (safe.isEmpty() || safe.startsWith(".")) throw FsException("Invalid name")
        val stem = safe.substringBeforeLast('.', safe)
        val ext = if (safe.contains('.')) "." + safe.substringAfterLast('.') else ""
        var candidate = File(dir, safe)
        var n = 2
        while (candidate.exists()) candidate = File(dir, "$stem $n$ext").also { n++ }
        return write(relOf(candidate), bytes)
    }

    fun isFeather(bytes: ByteArray) = parseHeader(bytes) != null

    fun setTitle(path: String, title: String) {
        val f = resolve(path)
        if (!f.isFile) throw FsException("Not found", 404)
        val bytes = f.readBytes()
        val h = parseHeader(bytes) ?: throw FsException("Not a feather file")
        val t = title.toByteArray(Charsets.UTF_8)
        val out = ByteBuffer.allocate(h.fixedLen + 4 + t.size + (bytes.size - h.zipOffset)).order(ByteOrder.LITTLE_ENDIAN)
        out.put(bytes, 0, h.fixedLen).putInt(t.size).put(t).put(bytes, h.zipOffset, bytes.size - h.zipOffset)
        write(relOf(f), out.array())
    }
}
