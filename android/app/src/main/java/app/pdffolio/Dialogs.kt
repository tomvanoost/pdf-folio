package app.pdffolio

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import java.io.File

@Composable
fun NameDialog(
    title: String,
    label: String,
    initial: String = "",
    confirm: String = "OK",
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length))) }
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value, onValueChange = { value = it }, label = { Text(label) },
                singleLine = true, modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = {
            TextButton(enabled = value.text.isNotBlank(), onClick = { onConfirm(value.text.trim()) }) { Text(confirm) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
}

enum class NewMode(val label: String) { BLANK("Blank"), AI("Generate with AI"), PHOTOS("From photos"), OFFICE("From Word/Excel/PowerPoint") }

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun NewPdfDialog(onDismiss: () -> Unit, onCreate: (String, PageSize, NewMode) -> Unit) {
    var name by remember { mutableStateOf("New document") }
    var size by remember { mutableStateOf(PageSize.A4) }
    var mode by remember { mutableStateOf(NewMode.BLANK) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New PDF") },
        text = {
            Column {
                // Blank or AI
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    NewMode.entries.filter { it != NewMode.OFFICE || Nutrient.available }.forEach { m ->
                        FilterChip(
                            selected = mode == m, onClick = { mode = m }, label = { Text(m.label) },
                            leadingIcon = { Icon(when (m) {
                                NewMode.BLANK -> Icons.Default.Description; NewMode.AI -> Icons.Default.AutoAwesome
                                NewMode.PHOTOS -> Icons.Default.PhotoLibrary; NewMode.OFFICE -> Icons.Default.UploadFile
                            }, null, Modifier.size(18.dp)) },
                        )
                    }
                }
                val hint = when (mode) {
                    NewMode.BLANK -> null
                    NewMode.AI -> "Opens a new PDF with an AI chat on the left. Just tell it what to write."
                    NewMode.PHOTOS -> "Pick one or more photos; each becomes a page. Works offline."
                    NewMode.OFFICE -> "Pick a Word, Excel, PowerPoint or other document; it is converted online by Nutrient. On the free Nutrient plan the PDF gets a red \"For Evaluation Purposes Only\" label."
                }
                if (hint != null) Text(
                    hint,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(12.dp))
                if (mode == NewMode.BLANK || mode == NewMode.AI) Text("Page size", style = MaterialTheme.typography.labelLarge)
                if (mode == NewMode.BLANK || mode == NewMode.AI) PageSize.entries.forEach { s ->
                    Row(
                        Modifier.fillMaxWidth().selectable(s == size) { size = s }.padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = s == size, onClick = { size = s })
                        Text(s.label)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = { onCreate(name.trim(), size, mode) }) {
                Text(when (mode) { NewMode.PHOTOS -> "Pick photos"; NewMode.OFFICE -> "Pick file"; else -> "Create" })
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun MoveDialog(root: File, moving: File, onDismiss: () -> Unit, onMove: (File) -> Unit) {
    val folders = remember(root) { FileOps.allFolders(root, maxDepth = 1) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Move \"${moving.name}\" to") },
        text = {
            LazyColumn(Modifier.heightIn(max = 400.dp)) {
                items(folders, key = { it.first.absolutePath }) { (dir, depth) ->
                    val isCurrent = dir.absolutePath == moving.parentFile?.absolutePath
                    val inside = moving.isDirectory && dir.absolutePath.startsWith(moving.absolutePath)
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable(enabled = !isCurrent && !inside) { onMove(dir) }
                            .padding(start = (depth * 16).dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(if (depth == 0) Icons.Default.Inbox else Icons.Default.Folder, null,
                            tint = if (isCurrent || inside) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Text(
                            if (depth == 0) "Unsorted" else dir.name,
                            color = if (isCurrent || inside) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun ConfirmDialog(title: String, text: String, confirm: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
