package app.audiobooks

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

data class Chapter(val file: String, val title: String, val durationMs: Long)

data class Book(
    val id: String,
    val title: String,
    val cover: String?,
    val chapters: List<Chapter>,
    val addedAt: Long,
    val lastPlayedAt: Long = 0,
    val chapterIndex: Int = 0,
    val positionMs: Long = 0,
    val finished: Boolean = false,
) {
    val totalMs: Long get() = chapters.sumOf { it.durationMs }

    /** Where chapter [index] starts, counted from the start of the first chapter. */
    fun chapterStartMs(index: Int): Long = chapters.take(index.coerceIn(0, chapters.size)).sumOf { it.durationMs }

    val elapsedMs: Long get() = if (finished) totalMs else chapterStartMs(chapterIndex) + positionMs

    val started: Boolean get() = lastPlayedAt > 0 && (chapterIndex > 0 || positionMs > 0)

    /** The chapter and position inside it for a point [ms] counted from the start of the book. */
    fun locate(ms: Long): Pair<Int, Long> {
        var rest = ms.coerceAtLeast(0)
        chapters.forEachIndexed { i, c ->
            if (rest < c.durationMs || i == chapters.lastIndex) return i to rest.coerceAtMost(c.durationMs)
            rest -= c.durationMs
        }
        return 0 to 0L
    }
}

/** The audiobooks on this phone: files under filesDir/books, the list and progress in library.json. */
object Library {
    private lateinit var root: File
    private val _books = MutableStateFlow<List<Book>>(emptyList())
    val books: StateFlow<List<Book>> = _books

    @Synchronized
    fun init(context: Context) {
        if (::root.isInitialized) return
        root = context.applicationContext.filesDir
        _books.value = load()
    }

    fun get(id: String): Book? = _books.value.firstOrNull { it.id == id }

    fun bookDir(id: String) = File(File(root, "books"), id)
    fun chapterFile(book: Book, index: Int) = File(bookDir(book.id), book.chapters[index].file)
    fun coverFile(book: Book): File? = book.cover?.let { File(bookDir(book.id), it) }?.takeIf { it.exists() }

    @Synchronized
    fun saveProgress(id: String, chapterIndex: Int, positionMs: Long, finished: Boolean = false) {
        val list = _books.value
        val b = list.firstOrNull { it.id == id } ?: return
        val updated = b.copy(
            chapterIndex = chapterIndex.coerceIn(0, (b.chapters.size - 1).coerceAtLeast(0)),
            positionMs = positionMs.coerceAtLeast(0),
            finished = finished,
            lastPlayedAt = System.currentTimeMillis(),
        )
        if (updated.copy(lastPlayedAt = b.lastPlayedAt) == b && b.lastPlayedAt > 0) return
        replace(list.map { if (it.id == id) updated else it })
    }

    /** The player knows a chapter's real length better than the tags did. */
    @Synchronized
    fun fixDuration(id: String, index: Int, durationMs: Long) {
        val b = get(id) ?: return
        val c = b.chapters.getOrNull(index) ?: return
        if (durationMs <= 0 || kotlin.math.abs(c.durationMs - durationMs) < 1000) return
        val chapters = b.chapters.toMutableList().also { it[index] = c.copy(durationMs = durationMs) }
        replace(_books.value.map { if (it.id == id) it.copy(chapters = chapters) else it })
    }

    @Synchronized
    fun delete(id: String) {
        bookDir(id).deleteRecursively()
        replace(_books.value.filterNot { it.id == id })
    }

    class ImportException(message: String) : Exception(message)

    /** Unpacks a ZIP of MP3s into a new book. [onFile] is told each MP3's name as it is copied. */
    fun import(context: Context, uri: Uri, onFile: (String) -> Unit = {}): Book {
        val name = displayName(context, uri)?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: "Audiobook"
        val input = context.contentResolver.openInputStream(uri) ?: throw ImportException("Could not open the file")
        return input.use { importZip(it, name, onFile) }
    }

    fun importZip(input: InputStream, title: String, onFile: (String) -> Unit = {}): Book {
        val id = UUID.randomUUID().toString()
        val dir = bookDir(id).apply { mkdirs() }
        try {
            val mp3s = mutableListOf<Pair<String, File>>() // original path, stored file
            val images = mutableListOf<Pair<String, File>>()
            ZipInputStream(input.buffered()).use { zip ->
                var n = 0
                while (true) {
                    val e = zip.nextEntry ?: break
                    val path = e.name.replace('\\', '/')
                    val base = path.substringAfterLast('/')
                    if (e.isDirectory || path.startsWith("__MACOSX/") || base.startsWith(".")) continue
                    val ext = base.substringAfterLast('.', "").lowercase()
                    when (ext) {
                        "mp3" -> {
                            onFile(base)
                            val f = File(dir, "%04d.mp3".format(n++))
                            f.outputStream().use { zip.copyTo(it) }
                            mp3s += path to f
                        }
                        "jpg", "jpeg", "png", "webp" -> {
                            val f = File(dir, "img${images.size}.$ext")
                            f.outputStream().use { zip.copyTo(it) }
                            images += path to f
                        }
                    }
                }
            }
            if (mp3s.isEmpty()) throw ImportException("This ZIP has no MP3 files")

            val ordered = mp3s.sortedWith { a, b -> naturalCompare(a.first, b.first) }
            val chapters = ordered.map { (path, file) ->
                val (tagTitle, duration) = readTags(file)
                val fileTitle = path.substringAfterLast('/').substringBeforeLast('.')
                Chapter(file.name, tagTitle?.takeIf { it.isNotBlank() } ?: fileTitle, duration)
            }

            // Cover: a picture in the ZIP (preferring one called cover/folder/front), else art inside the first MP3.
            val pick = images.firstOrNull { (p, _) ->
                val b = p.substringAfterLast('/').lowercase()
                b.startsWith("cover") || b.startsWith("folder") || b.startsWith("front")
            } ?: images.firstOrNull()
            var cover = pick?.second?.name
            images.filter { it.second.name != cover }.forEach { it.second.delete() }
            if (cover == null) {
                for ((_, f) in ordered) {
                    val art = embeddedPicture(f) ?: continue
                    File(dir, "cover.jpg").writeBytes(art)
                    cover = "cover.jpg"
                    break
                }
            }

            val book = Book(id, title, cover, chapters, addedAt = System.currentTimeMillis())
            synchronized(this) { replace(_books.value + book) }
            return book
        } catch (t: Throwable) {
            dir.deleteRecursively()
            throw t
        }
    }

    private fun readTags(f: File): Pair<String?, Long> = try {
        MediaMetadataRetriever().run {
            try {
                setDataSource(f.absolutePath)
                extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE) to
                    (extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L)
            } finally { release() }
        }
    } catch (_: Exception) { null to 0L }

    private fun embeddedPicture(f: File): ByteArray? = try {
        MediaMetadataRetriever().run {
            try { setDataSource(f.absolutePath); embeddedPicture } finally { release() }
        }
    } catch (_: Exception) { null }

    /** Sorts "Chapter 2" before "Chapter 10". */
    fun naturalCompare(a: String, b: String): Int {
        val ra = Regex("\\d+|\\D+").findAll(a.lowercase()).map { it.value }.toList()
        val rb = Regex("\\d+|\\D+").findAll(b.lowercase()).map { it.value }.toList()
        for (i in 0 until minOf(ra.size, rb.size)) {
            val x = ra[i]; val y = rb[i]
            val c = if (x[0].isDigit() && y[0].isDigit()) {
                val nx = x.trimStart('0'); val ny = y.trimStart('0')
                if (nx.length != ny.length) nx.length - ny.length else nx.compareTo(ny)
            } else x.compareTo(y)
            if (c != 0) return c
        }
        return ra.size - rb.size
    }

    private fun displayName(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Exception) { null } ?: uri.lastPathSegment?.substringAfterLast('/')

    // ---- storage ----

    private val listFile get() = File(root, "library.json")

    private fun replace(list: List<Book>) {
        _books.value = list
        val arr = JSONArray()
        list.forEach { b ->
            arr.put(JSONObject().apply {
                put("id", b.id); put("title", b.title); put("cover", b.cover ?: JSONObject.NULL)
                put("addedAt", b.addedAt); put("lastPlayedAt", b.lastPlayedAt)
                put("chapterIndex", b.chapterIndex); put("positionMs", b.positionMs); put("finished", b.finished)
                put("chapters", JSONArray().apply {
                    b.chapters.forEach { c ->
                        put(JSONObject().put("file", c.file).put("title", c.title).put("durationMs", c.durationMs))
                    }
                })
            })
        }
        val tmp = File(root, "library.json.tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(listFile)) { listFile.delete(); tmp.renameTo(listFile) }
    }

    private fun load(): List<Book> = try {
        if (!listFile.exists()) emptyList() else {
            val arr = JSONArray(listFile.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val ch = o.getJSONArray("chapters")
                Book(
                    id = o.getString("id"),
                    title = o.getString("title"),
                    cover = if (o.isNull("cover")) null else o.getString("cover"),
                    chapters = (0 until ch.length()).map { j ->
                        val c = ch.getJSONObject(j)
                        Chapter(c.getString("file"), c.getString("title"), c.getLong("durationMs"))
                    },
                    addedAt = o.getLong("addedAt"),
                    lastPlayedAt = o.optLong("lastPlayedAt"),
                    chapterIndex = o.optInt("chapterIndex"),
                    positionMs = o.optLong("positionMs"),
                    finished = o.optBoolean("finished"),
                )
            }
        }
    } catch (_: Exception) { emptyList() }

    /** For tests: point the library at another folder. */
    internal fun resetForTest(dir: File) { root = dir; _books.value = load() }
}
