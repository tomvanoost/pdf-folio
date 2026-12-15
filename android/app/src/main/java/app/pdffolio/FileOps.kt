package app.pdffolio

import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import java.io.IOException

data class Listing(val folders: List<File>, val pdfs: List<File>, val loading: Boolean = false)

enum class PageSize(val label: String, val rect: PDRectangle) {
    A4("A4 portrait", PDRectangle.A4),
    A4_LANDSCAPE("A4 landscape", PDRectangle(PDRectangle.A4.height, PDRectangle.A4.width)),
    LETTER("US Letter", PDRectangle.LETTER),
    A5("A5", PDRectangle.A5),
}

object FileOps {
    fun isPdf(f: File) = f.isFile && f.extension.equals("pdf", ignoreCase = true)

    fun list(dir: File, sort: SortMode): Listing {
        val all = dir.listFiles()?.toList().orEmpty()
        val folders = all.filter { it.isDirectory && !it.name.startsWith(".") }
            .sortedBy { it.name.lowercase() }
        val pdfs = all.filter { isPdf(it) }.let { list ->
            when (sort) {
                SortMode.NAME -> list.sortedBy { it.name.lowercase() }
                SortMode.DATE -> list.sortedByDescending { it.lastModified() }
                SortMode.PART_FIRST -> BookParts.sort(list, latestFirst = false)
                SortMode.PART_LATEST -> BookParts.sort(list, latestFirst = true)
            }
        }
        return Listing(folders, pdfs)
    }

    fun countPdfs(dir: File): Int = dir.listFiles()?.count { isPdf(it) } ?: 0

    fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), "_").trim().trim('.')

    fun uniqueFile(dir: File, baseName: String, ext: String = "pdf"): File {
        val base = sanitize(baseName).ifBlank { "Untitled" }
        val suffix = if (ext.isEmpty()) "" else ".$ext"
        var f = File(dir, base + suffix)
        var i = 2
        while (f.exists()) { f = File(dir, "$base ($i)$suffix"); i++ }
        return f
    }

    fun createFolder(parent: File, name: String): File {
        val clean = sanitize(name)
        if (clean.isBlank()) throw IOException("Please enter a folder name")
        val f = File(parent, clean)
        if (f.exists()) throw IOException("\"$clean\" already exists")
        if (!f.mkdirs()) throw IOException("Could not create folder (check storage permission)")
        return f
    }

    fun createBlankPdf(dir: File, name: String, size: PageSize): File {
        val target = uniqueFile(dir, name.removeSuffix(".pdf").removeSuffix(".PDF"))
        PDDocument().use { doc ->
            doc.addPage(PDPage(size.rect))
            doc.save(target)
        }
        return target
    }

    fun move(file: File, destDir: File): File {
        if (file.parentFile?.canonicalPath == destDir.canonicalPath) return file
        if (file.isDirectory && destDir.canonicalPath.startsWith(file.canonicalPath)) {
            throw IOException("Can't move a folder into itself")
        }
        val dest = if (file.isDirectory) uniqueFile(destDir, file.name, "")
        else uniqueFile(destDir, file.nameWithoutExtension, file.extension)
        if (!file.renameTo(dest)) {
            if (file.isDirectory) {
                file.copyRecursively(dest); file.deleteRecursively()
            } else {
                file.copyTo(dest); file.delete()
            }
        }
        return dest
    }

    fun rename(file: File, newName: String): File {
        var clean = sanitize(newName)
        if (clean.isBlank()) throw IOException("Please enter a name")
        if (file.isFile && !clean.endsWith(".pdf", true)) clean += ".pdf"
        val dest = File(file.parentFile, clean)
        if (dest.exists()) throw IOException("\"$clean\" already exists")
        if (!file.renameTo(dest)) throw IOException("Could not rename")
        return dest
    }

    fun delete(file: File) {
        if (!file.deleteRecursively()) throw IOException("Could not delete ${file.name}")
    }

    /** All folders below [root] (including root), depth-first, for the "Move to" dialog. */
    fun allFolders(root: File, maxDepth: Int = 5): List<Pair<File, Int>> {
        val out = mutableListOf<Pair<File, Int>>()
        fun walk(dir: File, depth: Int) {
            out += dir to depth
            if (depth >= maxDepth) return
            dir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?.sortedBy { it.name.lowercase() }
                ?.forEach { walk(it, depth + 1) }
        }
        walk(root, 0)
        return out
    }

    fun humanSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
    }
}
