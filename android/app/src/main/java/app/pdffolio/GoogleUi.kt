package app.pdffolio

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import java.io.File

private fun Context.activity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }
    return null
}

/** Returns a function that signs in with Google (showing Google's account screen when needed). */
@Composable
fun rememberGoogleSignIn(onDone: () -> Unit = {}): () -> Unit {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    fun fail(e: Throwable) = Toast.makeText(ctx, e.message ?: "Google sign-in failed", Toast.LENGTH_LONG).show()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val act = ctx.activity() ?: return@rememberLauncherForActivityResult
        if (r.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        scope.launch { runCatching { GoogleDrive.signInResult(act, r.data) }.onSuccess { onDone() }.onFailure(::fail) }
    }
    return {
        scope.launch {
            runCatching { GoogleDrive.signIn(ctx) }
                .onSuccess { sender -> if (sender != null) launcher.launch(IntentSenderRequest.Builder(sender).build()) else onDone() }
                .onFailure(::fail)
        }
    }
}

/** Account button for the home screen's top bar: sign in with Google, or see the account and sign out. */
@Composable
fun GoogleAccountButton(prefs: Prefs) {
    val ctx = LocalContext.current
    val signIn = rememberGoogleSignIn { GoogleDrive.sync(ctx, prefs.rootFolder) }
    val mail = GoogleDrive.email
    var menu by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { if (mail == null) signIn() else menu = true }) {
            if (mail == null) Icon(Icons.Default.AccountCircle, "Sign in with Google")
            else Box(Modifier.size(30.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) {
                Text(mail.take(1).uppercase(), color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Bold)
            }
        }
        DropdownMenu(menu, { menu = false }) {
            Text(mail.orEmpty(), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleSmall)
            Text(if (GoogleDrive.syncing) "Syncing with Google Drive…" else "Uploaded PDFs are in Google Drive › PDF Folio",
                Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            HorizontalDivider()
            DropdownMenuItem({ Text("Sync now") }, { menu = false; GoogleDrive.sync(ctx, prefs.rootFolder) },
                leadingIcon = { Icon(Icons.Default.CloudSync, null) })
            DropdownMenuItem({ Text("Sign out") }, { menu = false; GoogleDrive.signOut() }, leadingIcon = { Icon(Icons.Default.Logout, null) })
        }
    }
}

/** "Collaborate": invite someone by e-mail to work on this PDF with you (through Google Drive). */
@Composable
fun CollaborateDialog(file: File, prefs: Prefs, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val signIn = rememberGoogleSignIn { GoogleDrive.sync(ctx, prefs.rootFolder) }
    var email by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    val people by produceState(emptyList<GoogleDrive.Person>(), GoogleDrive.email, refresh) {
        value = if (GoogleDrive.email == null) emptyList() else runCatching { GoogleDrive.people(ctx, file) }.getOrDefault(emptyList())
    }
    val valid = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$").matches(email.trim())
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.GroupAdd, null) },
        title = { Text("Collaborate") },
        text = {
            Column {
                if (GoogleDrive.email == null) {
                    Text("Sign in with Google to invite people to work on \"${file.nameWithoutExtension}\" with you. The PDF is saved in your Google Drive.")
                } else {
                    Text("Invite someone to view and edit \"${file.nameWithoutExtension}\". They get an e-mail, and it shows up under Shared PDFs in their PDF Folio.",
                        style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = email, onValueChange = { email = it; message = null },
                        label = { Text("E-mail address") }, singleLine = true, enabled = !busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                    message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp)) }
                    val others = people.filter { !it.email.equals(GoogleDrive.email, true) }
                    if (others.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        Text("Working on it with you", style = MaterialTheme.typography.labelLarge)
                        others.forEach { p ->
                            Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Person, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(p.name.ifBlank { p.email } + if (p.role == "owner") " (owner)" else "", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (GoogleDrive.email == null) Button(onClick = signIn) { Text("Sign in with Google") }
            else Button(enabled = valid && !busy, onClick = {
                busy = true; message = null
                scope.launch {
                    val r = runCatching { GoogleDrive.invite(ctx, file, email) }
                    busy = false
                    r.onSuccess { message = "Invited ${email.trim()}"; email = ""; refresh++ }
                        .onFailure { message = it.message ?: "Couldn't invite them" }
                }
            }) { Text("Invite") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

/** The "Shared PDFs" bar on the home screen, like Continue reading: every PDF others shared with you. */
@Composable
fun SharedPdfsBar(prefs: Prefs, onOpen: (File) -> Unit, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    if (GoogleDrive.email == null) return
    val list = remember(GoogleDrive.version) { GoogleDrive.shared() }
    var opening by remember { mutableStateOf<String?>(null) }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.FolderShared, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            Text("Shared PDFs", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("  · ${list.size}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (GoogleDrive.syncing) { Spacer(Modifier.width(8.dp)); CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp) }
        }
        if (list.isEmpty()) {
            Text("PDFs that others share with you show up here.", Modifier.padding(start = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Column
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(horizontal = 4.dp)) {
            items(list, key = { it.id }) { s ->
                val local = GoogleDrive.localFile(ctx, s)
                val thumb by produceState(if (local.exists()) Thumbs.cached(local) else null, local.exists(), GoogleDrive.version) {
                    if (local.exists()) value = Thumbs.load(local, 240)
                }
                val onCard = MaterialTheme.colorScheme.onSecondaryContainer
                Row(
                    Modifier.width(260.dp).clip(RoundedCornerShape(18.dp))
                        .background(Brush.linearGradient(listOf(MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.primaryContainer)))
                        .clickable(enabled = opening == null) {
                            opening = s.id
                            scope.launch {
                                val r = runCatching { GoogleDrive.open(ctx, s) }
                                opening = null
                                r.onSuccess(onOpen).onFailure { Toast.makeText(ctx, it.message ?: "Couldn't open ${s.title}", Toast.LENGTH_LONG).show() }
                            }
                        }.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.width(54.dp).aspectRatio(0.72f).shadow(3.dp, RoundedCornerShape(8.dp)).clip(RoundedCornerShape(8.dp)).background(Color.White),
                        contentAlignment = Alignment.Center) {
                        val t = thumb
                        if (t != null) Image(t.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
                        else Icon(Icons.Default.PictureAsPdf, null, tint = Color(0xFFE5533D))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(s.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, color = onCard)
                        Text("From ${s.owner}" + if (s.canEdit) "" else " · view only", style = MaterialTheme.typography.labelSmall,
                            color = onCard.copy(alpha = 0.8f), modifier = Modifier.padding(top = 4.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (opening == s.id) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    else Icon(Icons.Default.PlayArrow, "Open", tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

/** Returns a function for "Upload to Google Account": signs in first when needed, then uploads the PDF. */
@Composable
fun rememberUploadToGoogle(prefs: Prefs): (File) -> Unit {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<File?>(null) }
    fun upload(f: File) {
        Toast.makeText(ctx, "Uploading ${f.nameWithoutExtension}…", Toast.LENGTH_SHORT).show()
        scope.launch {
            val r = runCatching { GoogleDrive.uploadNow(ctx, f) }
            Toast.makeText(ctx, r.fold({ "Saved in your Google account" }, { it.message ?: "Couldn't upload ${f.name}" }), Toast.LENGTH_LONG).show()
        }
    }
    val signIn = rememberGoogleSignIn { pending?.let { pending = null; upload(it) }; GoogleDrive.sync(ctx, prefs.rootFolder) }
    return { f -> if (GoogleDrive.email == null) { pending = f; signIn() } else upload(f) }
}

/** The "Account PDFs" bar: every PDF saved in your Google account. Tap one to get it on this device. */
@Composable
fun AccountPdfsBar(prefs: Prefs, onOpen: (File) -> Unit, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    if (GoogleDrive.email == null) return
    val list = remember(GoogleDrive.version) { GoogleDrive.account() }
    var opening by remember { mutableStateOf<String?>(null) }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Cloud, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            Text("Account PDFs", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("  · ${list.size}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (GoogleDrive.syncing) { Spacer(Modifier.width(8.dp)); CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp) }
        }
        if (list.isEmpty()) {
            Text("Use ⋮ › Upload to Google Account on a PDF. It then shows up here on every device with this account.",
                Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Column
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(horizontal = 4.dp)) {
            items(list, key = { it.id }) { a ->
                val local = remember(a.id, GoogleDrive.version) { GoogleDrive.localFor(a) }
                val thumb by produceState(local?.let { Thumbs.cached(it) }, local) { local?.let { value = Thumbs.load(it, 240) } }
                val onCard = MaterialTheme.colorScheme.onPrimaryContainer
                Row(
                    Modifier.width(260.dp).clip(RoundedCornerShape(18.dp))
                        .background(Brush.linearGradient(listOf(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.tertiaryContainer)))
                        .clickable(enabled = opening == null) {
                            opening = a.id
                            scope.launch {
                                val r = runCatching { GoogleDrive.openAccount(ctx, a, prefs.rootFolder) }
                                opening = null
                                r.onSuccess(onOpen).onFailure { Toast.makeText(ctx, it.message ?: "Couldn't open ${a.title}", Toast.LENGTH_LONG).show() }
                            }
                        }.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.width(54.dp).aspectRatio(0.72f).shadow(3.dp, RoundedCornerShape(8.dp)).clip(RoundedCornerShape(8.dp)).background(Color.White),
                        contentAlignment = Alignment.Center) {
                        val t = thumb
                        if (t != null) Image(t.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
                        else Icon(Icons.Default.PictureAsPdf, null, tint = Color(0xFFE5533D))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(a.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, color = onCard)
                        Text(if (local != null) "On this device" else "Tap to get it on this device", style = MaterialTheme.typography.labelSmall,
                            color = onCard.copy(alpha = 0.8f), modifier = Modifier.padding(top = 4.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (opening == a.id) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    else Icon(if (local != null) Icons.Default.PlayArrow else Icons.Default.CloudDownload, "Open", tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}
