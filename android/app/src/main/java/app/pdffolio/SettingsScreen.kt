package app.pdffolio

import android.os.Environment
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(prefs: Prefs, onBack: () -> Unit) {
    var picking by remember { mutableStateOf(false) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState())) {
            SectionTitle("Library")
            ListItem(
                headlineContent = { Text("PDF folder") },
                supportingContent = { Text(prefs.rootFolder.absolutePath.replace("/storage/emulated/0", "Internal storage")) },
                leadingContent = { Icon(Icons.Default.FolderOpen, null) },
                trailingContent = { TextButton(onClick = { picking = true }) { Text("Change") } },
                modifier = Modifier.clickable { picking = true },
            )
            Text(
                "The home screen shows every PDF and folder inside this folder.",
                Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            SectionTitle("Reading")
            ViewMode.entries.forEach { m ->
                Row(
                    Modifier.fillMaxWidth().selectable(m == prefs.viewMode) { prefs.viewMode = m }
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(m == prefs.viewMode, { prefs.viewMode = m })
                    Spacer(Modifier.width(8.dp))
                    Text(m.label)
                }
            }
            Spacer(Modifier.height(16.dp))
            SectionTitle("Sort PDFs by")
            SortMode.entries.forEach { m ->
                Row(
                    Modifier.fillMaxWidth().selectable(m == prefs.sortMode) { prefs.sortMode = m }
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(m == prefs.sortMode, { prefs.sortMode = m })
                    Spacer(Modifier.width(8.dp))
                    Text(m.label)
                }
            }
            Spacer(Modifier.height(16.dp))
            SectionTitle("AI (Google Gemini)")
            if (!Prefs.hasBuiltInKey) AiKeyField(prefs)
            else Text("AI is ready to use. No setup needed.", Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            listOf(Gemini.FAST to "Fastest (Flash-Lite, lower quality)", Gemini.SMART to "Best (Gemini 3 Flash, recommended)").forEach { (m, label) ->
                Row(
                    Modifier.fillMaxWidth().selectable(prefs.aiModel == m) { prefs.aiModel = m }
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(prefs.aiModel == m, { prefs.aiModel = m })
                    Spacer(Modifier.width(8.dp))
                    Text(label)
                }
            }
            Spacer(Modifier.height(24.dp))
            Text(
                "PDF Folio 1.10.2",
                Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
    }
    if (picking) FolderPickerDialog(
        start = prefs.rootFolder.takeIf { it.exists() } ?: Environment.getExternalStorageDirectory(),
        onDismiss = { picking = false },
        onPick = { prefs.rootFolder = it; picking = false },
    )
}

@Composable
fun AiKeyField(prefs: Prefs, modifier: Modifier = Modifier.padding(horizontal = 16.dp)) {
    var value by remember { mutableStateOf(if (Prefs.hasBuiltInKey) "" else prefs.aiKey) }
    var show by remember { mutableStateOf(false) }
    Column(modifier) {
        OutlinedTextField(
            value = value,
            onValueChange = { value = it; prefs.aiKey = it },
            label = { Text("Google AI API key") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            visualTransformation = if (show) androidx.compose.ui.text.input.VisualTransformation.None
                else androidx.compose.ui.text.input.PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { show = !show }) { Icon(if (show) Icons.Default.VisibilityOff else Icons.Default.Visibility, "Show key") }
            },
        )
        Text(
            if (value.isBlank()) "Paste your key from Google AI Studio to use \"Generate with AI\"."
            else "Saved on this phone only.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun SectionTitle(t: String) = Text(
    t, Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp),
    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
)

/** Browse the device storage and pick a folder. */
@Composable
fun FolderPickerDialog(start: File, onDismiss: () -> Unit, onPick: (File) -> Unit) {
    val ctx = LocalContext.current
    var dir by remember { mutableStateOf(start) }
    var newFolder by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }
    val volumes = remember {
        val internal = Environment.getExternalStorageDirectory()
        val others = ctx.getExternalFilesDirs(null).mapNotNull { it?.absolutePath?.substringBefore("/Android/data")?.let(::File) }
        (listOf(internal) + others).distinctBy { it.absolutePath }
    }
    val subdirs = remember(dir, tick) {
        dir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.sortedBy { it.name.lowercase() }.orEmpty()
    }
    val pdfCount = remember(dir, tick) { FileOps.countPdfs(dir) }
    val isVolumeRoot = volumes.any { it.absolutePath == dir.absolutePath }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose PDF folder") },
        text = {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    AssistChip(onClick = { dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) },
                        label = { Text("Downloads") }, leadingIcon = { Icon(Icons.Default.Download, null, Modifier.size(18.dp)) })
                    AssistChip(onClick = { dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS) },
                        label = { Text("Documents") }, leadingIcon = { Icon(Icons.Default.Description, null, Modifier.size(18.dp)) })
                }
                if (volumes.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    volumes.forEachIndexed { i, v ->
                        AssistChip(onClick = { dir = v }, label = { Text(if (i == 0) "Internal" else "SD card ${if (volumes.size > 2) i else ""}".trim()) },
                            leadingIcon = { Icon(Icons.Default.SdStorage, null, Modifier.size(18.dp)) })
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    dir.absolutePath.replace("/storage/emulated/0", "Internal storage"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Text("$pdfCount PDF${if (pdfCount == 1) "" else "s"} in this folder", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary)
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                LazyColumn(Modifier.heightIn(min = 120.dp, max = 320.dp)) {
                    if (!isVolumeRoot && dir.parentFile != null) item {
                        PickerRow(Icons.Default.DriveFolderUpload, "..") { dir = dir.parentFile!! }
                    }
                    items(subdirs, key = { it.absolutePath }) { d -> PickerRow(Icons.Default.Folder, d.name) { dir = d } }
                    item { PickerRow(Icons.Default.CreateNewFolder, "New folder here") { newFolder = true } }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onPick(dir) }) { Text("Use this folder") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
    if (newFolder) NameDialog("New folder", "Folder name", confirm = "Create", onDismiss = { newFolder = false }) { name ->
        newFolder = false
        runCatching { FileOps.createFolder(dir, name) }.onSuccess { dir = it; tick++ }
    }
}

@Composable
private fun PickerRow(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(12.dp))
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
