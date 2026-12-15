package app.pdffolio

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private val Suggestions = listOf(
    "A CV for a junior web developer",
    "An invoice for 3 hours of design work at €60/hour",
    "A one-page summary about solar energy",
    "A weekly meal plan as a table",
    "A birthday party invitation",
)

/** The AI chat: a button on the left edge that opens a sidebar. One chat per PDF. */
@Composable
fun AiSidebar(
    open: Boolean, onOpen: () -> Unit, onClose: () -> Unit,
    chat: List<ChatMsg>, busy: Boolean, prefs: Prefs, onSend: (String) -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        // Button on the left edge
        AnimatedVisibility(!open, Modifier.align(Alignment.CenterStart), enter = fadeIn(), exit = fadeOut()) {
            Surface(
                onClick = onOpen,
                shape = RoundedCornerShape(topEnd = 24.dp, bottomEnd = 24.dp),
                shadowElevation = 8.dp,
                color = Color.Transparent,
            ) {
                Box(
                    Modifier.background(Brush.verticalGradient(listOf(Color(0xFF7C4DFF), Color(0xFFD32F2F))))
                        .padding(start = 10.dp, end = 14.dp, top = 16.dp, bottom = 16.dp),
                ) {
                    if (busy) CircularProgressIndicator(Modifier.size(24.dp), color = Color.White, strokeWidth = 2.dp)
                    else Icon(Icons.Default.AutoAwesome, "AI chat", tint = Color.White)
                }
            }
        }
        // Scrim
        AnimatedVisibility(open, enter = fadeIn(), exit = fadeOut()) {
            Box(
                Modifier.fillMaxSize().background(Color(0x66000000))
                    .clickable(remember { MutableInteractionSource() }, null, onClick = onClose),
            )
        }
        // Sidebar
        AnimatedVisibility(
            open, Modifier.align(Alignment.CenterStart),
            enter = slideInHorizontally { -it }, exit = slideOutHorizontally { -it },
        ) {
            BoxWithConstraints {
                val w = minOf(maxWidth * 0.9f, 400.dp)
                Surface(
                    Modifier.width(w).fillMaxHeight(),
                    shape = RoundedCornerShape(topEnd = 28.dp, bottomEnd = 28.dp),
                    color = MaterialTheme.colorScheme.surface, shadowElevation = 16.dp,
                ) {
                    ChatPanel(chat, busy, prefs, onSend, onClose)
                }
            }
        }
    }
}

@Composable
private fun ChatPanel(chat: List<ChatMsg>, busy: Boolean, prefs: Prefs, onSend: (String) -> Unit, onClose: () -> Unit) {
    var input by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    LaunchedEffect(chat.size, busy) { if (chat.isNotEmpty()) list.animateScrollToItem(chat.size + if (busy) 1 else 0) }
    fun send() { val t = input.trim(); if (t.isNotEmpty() && !busy) { onSend(t); input = "" } }

    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(36.dp).clip(RoundedCornerShape(12.dp))
                    .background(Brush.linearGradient(listOf(Color(0xFF7C4DFF), Color(0xFFD32F2F)))),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Default.AutoAwesome, null, tint = Color.White, modifier = Modifier.size(20.dp)) }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("AI writer", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("Say what the PDF should be", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Close") }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (prefs.aiKey.isBlank()) {
            Column(Modifier.padding(16.dp)) {
                Text("To use the AI, paste your Google AI API key once:", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                AiKeyField(prefs, Modifier)
            }
        }
        LazyColumn(
            state = list, modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (chat.isEmpty()) item {
                Column {
                    Text("What should this PDF be?", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(4.dp))
                    Text("Describe it and the AI writes it. Then keep chatting to change things, like \"make the title blue\" or \"add a page about prices\".",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(12.dp))
                    Suggestions.forEach { sug ->
                        SuggestionChip(onClick = { input = sug }, label = { Text(sug) }, modifier = Modifier.padding(vertical = 2.dp))
                    }
                }
            }
            items(chat) { m -> Bubble(m) }
            if (busy) item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("Writing your PDF…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.Bottom) {
            OutlinedTextField(
                value = input, onValueChange = { input = it }, modifier = Modifier.weight(1f),
                placeholder = { Text("Tell the AI what to do…") }, maxLines = 5,
                shape = RoundedCornerShape(24.dp),
            )
            Spacer(Modifier.width(8.dp))
            FilledIconButton(onClick = ::send, enabled = input.isNotBlank() && !busy, modifier = Modifier.size(52.dp)) {
                Icon(Icons.AutoMirrored.Filled.Send, "Send")
            }
        }
    }
}

@Composable
private fun Bubble(m: ChatMsg) {
    val mine = m.fromUser
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Surface(
            shape = RoundedCornerShape(
                topStart = 18.dp, topEnd = 18.dp,
                bottomStart = if (mine) 18.dp else 4.dp, bottomEnd = if (mine) 4.dp else 18.dp,
            ),
            color = when {
                m.isError -> MaterialTheme.colorScheme.errorContainer
                mine -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.surfaceContainerHigh
            },
            modifier = Modifier.widthIn(max = 300.dp),
        ) {
            Text(
                m.text, Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                color = when {
                    m.isError -> MaterialTheme.colorScheme.onErrorContainer
                    mine -> MaterialTheme.colorScheme.onPrimary
                    else -> MaterialTheme.colorScheme.onSurface
                },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}
