package app.pdffolio

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Nutrient (nutrient.io) cloud processing: OCR and Office → PDF. */
object Nutrient {
    val available get() = Prefs.nutrientKey.isNotBlank()

    /** Text recognition on a scanned PDF; writes a searchable copy to [out]. */
    fun ocr(input: File, out: File) {
        val instr = JSONObject()
            .put("parts", JSONArray().put(JSONObject().put("file", "document")))
            .put("actions", JSONArray().put(JSONObject().put("type", "ocr").put("language", JSONArray().put("dutch").put("english"))))
        build(instr, "document", input, input.name, out)
    }

    /** Converts a Word / Excel / PowerPoint (etc.) file to PDF. */
    fun convert(input: File, fileName: String, out: File) {
        val instr = JSONObject().put("parts", JSONArray().put(JSONObject().put("file", "document")))
        build(instr, "document", input, fileName, out)
    }

    private fun build(instructions: JSONObject, field: String, file: File, fileName: String, out: File) {
        if (!available) throw IOException("Nutrient is not set up in this version of the app")
        val boundary = "----PdfFolio" + System.nanoTime()
        val conn = URL("https://api.nutrient.io/build").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 20_000
            conn.readTimeout = 300_000
            conn.doOutput = true
            conn.setChunkedStreamingMode(64 * 1024)
            conn.setRequestProperty("Authorization", "Bearer ${Prefs.nutrientKey}")
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            DataOutputStream(conn.outputStream).use { o ->
                fun line(s: String) = o.write((s + "\r\n").toByteArray())
                line("--$boundary")
                line("Content-Disposition: form-data; name=\"instructions\"")
                line("Content-Type: application/json"); line("")
                line(instructions.toString())
                line("--$boundary")
                line("Content-Disposition: form-data; name=\"$field\"; filename=\"${fileName.replace("\"", "")}\"")
                line("Content-Type: application/octet-stream"); line("")
                file.inputStream().use { it.copyTo(o) }
                line("")
                line("--$boundary--")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val msg = runCatching { JSONObject(err).optString("details", JSONObject(err).optString("message")) }.getOrNull()
                throw IOException(when (code) {
                    401, 403 -> "Nutrient did not accept the key."
                    402 -> "The Nutrient account has run out of credits."
                    413 -> "That file is too big."
                    else -> "Nutrient error $code${if (!msg.isNullOrBlank()) ": $msg" else ""}"
                })
            }
            val tmp = File(out.path + ".part")
            conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            if (!tmp.renameTo(out)) { tmp.copyTo(out, overwrite = true); tmp.delete() }
        } finally { conn.disconnect() }
    }
}

/** Makes a PDF from photos, on the phone (no internet needed). One photo per page. */
object PhotoPdf {
    fun create(bitmaps: List<Bitmap>, out: File) {
        PDDocument().use { doc ->
            for (bmp in bitmaps) {
                val landscape = bmp.width > bmp.height
                val size = if (landscape) PDRectangle(PDRectangle.A4.height, PDRectangle.A4.width) else PDRectangle.A4
                val page = PDPage(size); doc.addPage(page)
                val margin = 18f
                val s = minOf((size.width - 2 * margin) / bmp.width, (size.height - 2 * margin) / bmp.height)
                val w = bmp.width * s; val h = bmp.height * s
                val img = if (bmp.hasAlpha()) LosslessFactory.createFromImage(doc, bmp) else JPEGFactory.createFromImage(doc, bmp, 0.88f)
                PDPageContentStream(doc, page).use { it.drawImage(img, (size.width - w) / 2, (size.height - h) / 2, w, h) }
            }
            doc.save(out)
        }
    }
}

/** Copies a picked file (content://) into the cache, keeping its name. */
fun copyUriToCache(ctx: Context, uri: Uri): Pair<File, String> {
    var name = "document"
    ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0)?.let { name = it }
    }
    val dir = File(ctx.cacheDir, "import").apply { mkdirs() }
    val f = File(dir, FileOps.sanitize(name).ifBlank { "document" })
    ctx.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
    return f to name
}
