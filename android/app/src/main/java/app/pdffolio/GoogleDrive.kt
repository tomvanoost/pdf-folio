package app.pdffolio

import android.app.Activity
import android.content.Context
import android.content.IntentSender
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Your Google account: PDFs are kept in a "PDF Folio" folder in your Google Drive, you can invite people to
 * work on a PDF with you, and PDFs others shared with you can be opened (and their changes saved back).
 * Uses Google's authorization API (no password in the app) and the Drive REST API.
 */
object GoogleDrive {
    private const val API = "https://www.googleapis.com/drive/v3"
    private const val UPLOAD = "https://www.googleapis.com/upload/drive/v3"
    private val SCOPES = listOf(Scope("https://www.googleapis.com/auth/drive"), Scope("email"))

    /** The signed-in Google account's e-mail, or null. */
    var email by mutableStateOf<String?>(null)
        private set
    /** Bumped when the list of shared PDFs or the sync state changes. */
    var version by mutableIntStateOf(0)
        private set
    var syncing by mutableStateOf(false)
        private set

    private lateinit var sp: android.content.SharedPreferences
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncLock = Mutex()

    fun init(ctx: Context) {
        if (::sp.isInitialized) return
        sp = ctx.applicationContext.getSharedPreferences("google", Context.MODE_PRIVATE)
        email = sp.getString("email", null)
        filesDir = ctx.applicationContext.filesDir
        sharedCache = runCatching { parseShared(org.json.JSONArray(sp.getString("sharedList", "[]"))) }.getOrDefault(emptyList())
        accountCache = runCatching { parseAccount(org.json.JSONArray(sp.getString("accountList", "[]"))) }.getOrDefault(emptyList())
    }

    /** For tests: read the saved account again. */
    internal fun reloadForTest(ctx: Context) { sp = ctx.applicationContext.getSharedPreferences("google", Context.MODE_PRIVATE); email = sp.getString("email", null)
        filesDir = ctx.applicationContext.filesDir
        sharedCache = runCatching { parseShared(org.json.JSONArray(sp.getString("sharedList", "[]"))) }.getOrDefault(emptyList())
        accountCache = runCatching { parseAccount(org.json.JSONArray(sp.getString("accountList", "[]"))) }.getOrDefault(emptyList()); version++ }

    private fun request() = AuthorizationRequest.builder().setRequestedScopes(SCOPES).build()

    private suspend fun authorize(ctx: Context): AuthorizationResult = suspendCancellableCoroutine { c ->
        Identity.getAuthorizationClient(ctx).authorize(request())
            .addOnSuccessListener { c.resume(it) }
            .addOnFailureListener { c.resumeWithException(IOException(it.message ?: "Google sign-in failed", it)) }
    }

    /** Starts signing in. Returns an IntentSender to show Google's account screen, or null when already allowed. */
    suspend fun signIn(ctx: Context): IntentSender? {
        val r = authorize(ctx)
        if (r.hasResolution()) return r.pendingIntent?.intentSender
        finishSignIn(ctx, r)
        return null
    }

    /** After Google's account screen came back. */
    suspend fun signInResult(activity: Activity, data: android.content.Intent?) {
        val r = Identity.getAuthorizationClient(activity).getAuthorizationResultFromIntent(data)
        finishSignIn(activity, r)
    }

    private suspend fun finishSignIn(ctx: Context, r: AuthorizationResult) {
        val token = r.accessToken ?: throw IOException("Google didn't give access")
        val me = withContext(Dispatchers.IO) { JSONObject(call("GET", "$API/about?fields=user", token)).getJSONObject("user") }
        val mail = me.optString("emailAddress").ifBlank { me.optString("displayName") }
        sp.edit().putString("email", mail).apply()
        email = mail
        version++
    }

    fun signOut() {
        sp.edit().clear().apply()
        sharedCache = emptyList(); accountCache = emptyList()
        email = null
        version++
    }

    /** A fresh access token, without any screen (null when signed out or access was taken away). */
    private suspend fun token(ctx: Context): String {
        if (email == null) throw IOException("Sign in with Google first")
        val r = authorize(ctx)
        if (r.hasResolution()) throw IOException("Sign in with Google again")
        return r.accessToken ?: throw IOException("Sign in with Google again")
    }

    // ---- Drive REST ----

    private fun call(method: String, url: String, token: String, body: ByteArray? = null, type: String = "application/json"): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = if (method == "PATCH") "POST" else method
        if (method == "PATCH") c.setRequestProperty("X-HTTP-Method-Override", "PATCH")
        c.setRequestProperty("Authorization", "Bearer $token")
        c.connectTimeout = 20_000; c.readTimeout = 60_000
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", type)
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
        }
        try {
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
            if (code >= 400) {
                val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrNull()
                throw IOException(msg ?: "Google Drive answered $code")
            }
            return text
        } finally { c.disconnect() }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun folderId(token: String): String {
        sp.getString("folder", null)?.let { return it }
        val q = "name='PDF Folio' and mimeType='application/vnd.google-apps.folder' and 'root' in parents and trashed=false"
        val found = JSONObject(call("GET", "$API/files?q=${enc(q)}&fields=files(id)", token)).getJSONArray("files")
        val id = if (found.length() > 0) found.getJSONObject(0).getString("id") else
            JSONObject(call("POST", "$API/files?fields=id", token,
                JSONObject().put("name", "PDF Folio").put("mimeType", "application/vnd.google-apps.folder").toString().toByteArray())).getString("id")
        sp.edit().putString("folder", id).apply()
        return id
    }

    /** Uploads [file] as a new Drive file (in [parent]) or as new contents of [id]; returns the Drive id. */
    private fun upload(token: String, file: File, id: String?, parent: String?): String = uploadMeta(token, file, id, parent).getString("id")

    private fun uploadMeta(token: String, file: File, id: String?, parent: String?): JSONObject {
        val boundary = "pdffolio${System.nanoTime()}"
        val meta = JSONObject().put("name", file.name).apply {
            if (id == null) { put("mimeType", "application/pdf"); parent?.let { put("parents", org.json.JSONArray().put(it)) } }
        }
        val head = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$meta\r\n--$boundary\r\nContent-Type: application/pdf\r\n\r\n"
        val body = head.toByteArray() + file.readBytes() + "\r\n--$boundary--\r\n".toByteArray()
        val url = if (id == null) "$UPLOAD/files?uploadType=multipart&fields=id,modifiedTime" else "$UPLOAD/files/$id?uploadType=multipart&fields=id,modifiedTime"
        return JSONObject(call(if (id == null) "POST" else "PATCH", url, token, body, "multipart/related; boundary=$boundary"))
    }

    private fun stamp(f: File) = "${f.lastModified()}:${f.length()}"

    /** Drive id of one of your own PDFs (uploading it first when needed, or its changes). */
    private fun ensureUploaded(token: String, pdf: File): String {
        val key = "own:" + pdf.absolutePath
        val saved = sp.getString(key, null)?.split('|')
        if (saved != null && saved.size >= 2 && saved[1] == stamp(pdf)) return saved[0]
        val r = uploadMeta(token, pdf, saved?.getOrNull(0), folderId(token))
        val id = r.getString("id")
        sp.edit().putString(key, "$id|${stamp(pdf)}").putString("mod:$id", r.optString("modifiedTime")).apply()
        return id
    }

    /** True when [pdf] is in your Google account. */
    fun isUploaded(pdf: File) = ::sp.isInitialized && sp.contains("own:" + pdf.absolutePath)

    /** "Upload to Google Account": saves [pdf] in Google Drive › PDF Folio (and keeps it up to date from then on). */
    suspend fun uploadNow(ctx: Context, pdf: File) = withContext(Dispatchers.IO) {
        val token = token(ctx)
        ensureUploaded(token, pdf)
        runCatching { refreshAccount(token) }
        withContext(Dispatchers.Main) { version++ }
    }

    // ---- your account's PDFs (Google Drive › PDF Folio) ----

    data class AccountPdf(val id: String, val name: String, val modified: String, val size: Long) {
        val title get() = name.removeSuffix(".pdf").removeSuffix(".PDF")
    }

    private var accountCache: List<AccountPdf> = emptyList()
    fun account(): List<AccountPdf> = accountCache

    private fun parseAccount(arr: org.json.JSONArray) = (0 until arr.length()).map { arr.getJSONObject(it) }
        .map { AccountPdf(it.getString("id"), it.optString("name"), it.optString("modifiedTime"), it.optString("size").toLongOrNull() ?: 0L) }

    private fun refreshAccount(token: String) {
        val q = "'${folderId(token)}' in parents and mimeType='application/pdf' and trashed=false"
        val arr = JSONObject(call("GET", "$API/files?q=${enc(q)}&orderBy=modifiedTime desc&pageSize=200&fields=files(id,name,modifiedTime,size)", token))
            .getJSONArray("files")
        accountCache = parseAccount(arr)
        sp.edit().putString("accountList", arr.toString()).apply()
    }

    /** The PDF on this device that belongs to [a], if any. */
    fun localFor(a: AccountPdf): File? = sp.all.entries.firstOrNull { (k, v) -> k.startsWith("own:") && (v as? String)?.substringBefore('|') == a.id }
        ?.key?.removePrefix("own:")?.let(::File)?.takeIf { it.exists() }

    /** Gets an account PDF onto this device (into [library], or refreshes the copy here) and returns it, ready to open. */
    suspend fun openAccount(ctx: Context, a: AccountPdf, library: File): File = withContext(Dispatchers.IO) {
        val here = localFor(a)
        if (here != null) {
            val saved = sp.getString("own:" + here.absolutePath, null)?.split('|')
            val changedHere = saved?.getOrNull(1) != stamp(here)
            val newerThere = sp.getString("mod:${a.id}", null) != a.modified
            if (changedHere || !newerThere) return@withContext here // your edits are sent at the next sync
        }
        val token = token(ctx)
        val target = here ?: FileOps.uniqueFile(library, a.title)
        download(token, a.id, target)
        sp.edit().putString("own:" + target.absolutePath, "${a.id}|${stamp(target)}").putString("mod:${a.id}", a.modified).apply()
        withContext(Dispatchers.Main) { version++ }
        target
    }

    private fun download(token: String, id: String, f: File) {
        f.parentFile?.mkdirs()
        val c = URL("$API/files/$id?alt=media").openConnection() as HttpURLConnection
        c.setRequestProperty("Authorization", "Bearer $token")
        try {
            if (c.responseCode != 200) throw IOException("Couldn't download ${f.name} (${c.responseCode})")
            val part = File(f.path + ".part")
            c.inputStream.use { i -> part.outputStream().use { i.copyTo(it) } }
            if (!part.renameTo(f)) { f.delete(); part.renameTo(f) }
        } finally { c.disconnect() }
    }

    /** Sends changes of uploaded PDFs, and refreshes the Account PDFs and Shared PDFs lists. */
    fun sync(ctx: Context, library: File) {
        if (email == null || syncLock.isLocked) return
        val app = ctx.applicationContext
        scope.launch {
            syncLock.withLock {
                syncing = true
                try {
                    val token = token(app)
                    // only PDFs you uploaded: send the ones you changed here
                    sp.all.keys.filter { it.startsWith("own:") }.map { File(it.removePrefix("own:")) }.filter { it.exists() }.forEach { f ->
                        runCatching { ensureUploaded(token, f) }
                    }
                    runCatching { refreshAccount(token) }
                    syncShared(token)
                } catch (_: Exception) {
                } finally { syncing = false; version++ }
            }
        }
    }

    // ---- collaborating ----

    data class Person(val email: String, val name: String, val role: String)

    /** Invites [who] to edit [pdf] (Google sends them an e-mail). The PDF is saved to your Drive first. */
    suspend fun invite(ctx: Context, pdf: File, who: String) = withContext(Dispatchers.IO) {
        val token = token(ctx)
        val id = sharedIdFor(pdf) ?: ensureUploaded(token, pdf)
        call("POST", "$API/files/$id/permissions?sendNotificationEmail=true&emailMessage=${enc("I'd like to work on this PDF with you in PDF Folio.")}", token,
            JSONObject().put("type", "user").put("role", "writer").put("emailAddress", who.trim()).toString().toByteArray())
    }

    /** Who can open [pdf] on Google Drive (empty when it isn't on Drive yet). */
    suspend fun people(ctx: Context, pdf: File): List<Person> = withContext(Dispatchers.IO) {
        val id = sharedIdFor(pdf) ?: sp.getString("own:" + pdf.absolutePath, null)?.substringBefore('|') ?: return@withContext emptyList()
        val arr = JSONObject(call("GET", "$API/files/$id/permissions?fields=permissions(emailAddress,displayName,role,type)", token(ctx)))
            .getJSONArray("permissions")
        (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.optString("type") == "user" }
            .map { Person(it.optString("emailAddress"), it.optString("displayName"), it.optString("role")) }
    }

    // ---- shared with you ----

    data class Shared(val id: String, val name: String, val owner: String, val modified: String, val canEdit: Boolean) {
        val title get() = name.removeSuffix(".pdf").removeSuffix(".PDF")
    }

    private var sharedCache: List<Shared> = emptyList()
    fun shared(): List<Shared> = sharedCache

    private fun sharedDir(ctx: Context) = File(ctx.filesDir, "shared")
    private var filesDir: File? = null

    /** The local copy of a shared PDF. */
    fun localFile(ctx: Context, s: Shared): File = File(File(sharedDir(ctx), s.id), s.name.ifBlank { "Shared.pdf" }.let { if (it.endsWith(".pdf", true)) it else "$it.pdf" })

    /** The Drive id when [pdf] is the local copy of a PDF shared with you. */
    private fun sharedIdFor(pdf: File): String? {
        val dir = filesDir ?: return null
        val parent = pdf.parentFile ?: return null
        return if (parent.parentFile == File(dir, "shared")) parent.name else null
    }

    private fun parseShared(arr: org.json.JSONArray) = (0 until arr.length()).map { arr.getJSONObject(it) }.map { o ->
        val owner = o.optJSONArray("owners")?.optJSONObject(0)
        Shared(o.getString("id"), o.optString("name"), owner?.optString("displayName")?.ifBlank { null } ?: owner?.optString("emailAddress").orEmpty(),
            o.optString("modifiedTime"), o.optJSONObject("capabilities")?.optBoolean("canEdit") == true)
    }

    private fun syncShared(token: String) {
        val q = "sharedWithMe and mimeType='application/pdf' and trashed=false"
        val arr = JSONObject(call("GET", "$API/files?q=${enc(q)}&orderBy=modifiedTime desc&pageSize=100" +
            "&fields=files(id,name,modifiedTime,capabilities(canEdit),owners(displayName,emailAddress))", token)).getJSONArray("files")
        sharedCache = parseShared(arr)
        sp.edit().putString("sharedList", arr.toString()).apply()
        // send your changes to shared PDFs back to their owner's Drive
        val dir = filesDir ?: return
        for (s in sharedCache) {
            val f = File(File(File(dir, "shared"), s.id), s.name.let { if (it.endsWith(".pdf", true)) it else "$it.pdf" })
            val saved = sp.getString("shared:" + s.id, null) ?: continue
            if (f.exists() && s.canEdit && stamp(f) != saved.substringAfter('|')) {
                runCatching { upload(token, f, s.id, null); sp.edit().putString("shared:" + s.id, "${s.modified}|${stamp(f)}").apply() }
            }
        }
    }

    /** Downloads (or refreshes) a shared PDF and returns its local copy, ready to open. */
    suspend fun open(ctx: Context, s: Shared): File = withContext(Dispatchers.IO) {
        val f = localFile(ctx, s)
        val saved = sp.getString("shared:" + s.id, null)
        val unchangedHere = saved != null && f.exists() && stamp(f) == saved.substringAfter('|')
        if (f.exists() && (saved?.substringBefore('|') == s.modified || !unchangedHere)) return@withContext f // up to date, or your edits wait to be sent
        download(token(ctx), s.id, f)
        sp.edit().putString("shared:" + s.id, "${s.modified}|${stamp(f)}").apply()
        f
    }
}
