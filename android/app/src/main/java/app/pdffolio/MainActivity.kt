package app.pdffolio

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

sealed interface Screen {
    data object Home : Screen
    data object Settings : Screen
    data class Viewer(val file: File, val saveTarget: File? = null, val page: Int? = null) : Screen
    data object Search : Screen
    data class Editor(val file: File, val target: File, val ai: Boolean = false) : Screen
    data class Audiobook(val folder: File) : Screen
}

class MainActivity : ComponentActivity() {
    private val externalFile = mutableStateOf<File?>(null)
    private val storageGranted = mutableStateOf(false)
    private val externalAudiobook = mutableStateOf<File?>(null)
    private var prefs: Prefs? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        PDFBoxResourceLoader.init(applicationContext)
        Fonts.init(this)
        val prefs = Prefs(this).also { this.prefs = it }
        GoogleDrive.init(this)
        storageGranted.value = StorageAccess.has(this)
        if (savedInstanceState == null) handleIntent(intent)
        setContent {
            AppTheme {
                App(prefs, storageGranted.value, { storageGranted.value = StorageAccess.has(this) }, externalFile, externalAudiobook)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        storageGranted.value = StorageAccess.has(this)
        Updater.onResume(this)
        prefs?.let { GoogleDrive.sync(this, it.rootFolder) } // save new or changed PDFs to Google Drive, fetch shared ones
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** A PDF opened from another app (e.g. a file manager or e-mail). */
    private fun handleIntent(intent: Intent?) {
        // from the widget: open an audiobook's player
        intent?.getStringExtra(Widgets.EXTRA_AUDIOBOOK)?.let { externalAudiobook.value = File(it); return }
        val uri = intent?.data ?: return
        if (intent.action != Intent.ACTION_VIEW) return
        lifecycleScope.launch {
            val f = withContext(Dispatchers.IO) {
                runCatching {
                    if (uri.scheme == "file") File(uri.path!!) else copyToCache(uri)
                }.getOrNull()
            }
            externalFile.value = f
        }
    }

    private fun copyToCache(uri: Uri): File {
        var name = "Document.pdf"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { name = it }
        }
        if (!name.endsWith(".pdf", true)) name += ".pdf"
        val dir = File(cacheDir, "opened").apply { mkdirs() }
        val out = File(dir, FileOps.sanitize(name))
        contentResolver.openInputStream(uri)!!.use { input -> out.outputStream().use { input.copyTo(it) } }
        return out
    }
}

object StorageAccess {
    fun has(ctx: android.content.Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
}

// Deep indigo with a warm coral accent: calm for reading, clear for actions.
private val LightColors = lightColorScheme(
    primary = Color(0xFF4338CA), onPrimary = Color.White,
    primaryContainer = Color(0xFFE2E0FF), onPrimaryContainer = Color(0xFF1B1464),
    secondary = Color(0xFF5B5D72), onSecondary = Color.White,
    secondaryContainer = Color(0xFFE4E3F5), onSecondaryContainer = Color(0xFF1A1B2C),
    tertiary = Color(0xFFE2553F), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFDCD4), onTertiaryContainer = Color(0xFF3E0700),
    background = Color(0xFFF4F4FA), onBackground = Color(0xFF1A1B23),
    surface = Color(0xFFFFFFFF), onSurface = Color(0xFF1A1B23),
    surfaceVariant = Color(0xFFE8E8F2), onSurfaceVariant = Color(0xFF55576A),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF7F7FC),
    surfaceContainer = Color(0xFFF0F0F8), surfaceContainerHigh = Color(0xFFEAEAF4), surfaceContainerHighest = Color(0xFFE3E3EF),
    outline = Color(0xFF8A8BA0), outlineVariant = Color(0xFFD9D9E6),
)
private val DarkColors = darkColorScheme(
    primary = Color(0xFFB9B4FF), onPrimary = Color(0xFF221A7A),
    primaryContainer = Color(0xFF3A31A8), onPrimaryContainer = Color(0xFFE2E0FF),
    secondary = Color(0xFFC5C5DC), secondaryContainer = Color(0xFF3B3D52), onSecondaryContainer = Color(0xFFE4E3F5),
    tertiary = Color(0xFFFFB4A5), onTertiary = Color(0xFF5F1407),
    tertiaryContainer = Color(0xFF8A2A1A), onTertiaryContainer = Color(0xFFFFDCD4),
    background = Color(0xFF111218), onBackground = Color(0xFFE4E4EE),
    surface = Color(0xFF181920), onSurface = Color(0xFFE4E4EE),
    surfaceVariant = Color(0xFF2A2B36), onSurfaceVariant = Color(0xFFC6C6D6),
    surfaceContainerLowest = Color(0xFF0D0E13), surfaceContainerLow = Color(0xFF1C1D25),
    surfaceContainer = Color(0xFF21222B), surfaceContainerHigh = Color(0xFF2B2C36), surfaceContainerHighest = Color(0xFF363742),
    outline = Color(0xFF8F90A5), outlineVariant = Color(0xFF3F4050),
)

/** Lato for the interface, PT Serif for big titles: a clean, bookish look. */
private val Sans = androidx.compose.ui.text.font.FontFamily(
    androidx.compose.ui.text.font.Font(R.font.lato_regular, androidx.compose.ui.text.font.FontWeight.Normal),
    androidx.compose.ui.text.font.Font(R.font.lato_bold, androidx.compose.ui.text.font.FontWeight.Bold),
    androidx.compose.ui.text.font.Font(R.font.lato_bold, androidx.compose.ui.text.font.FontWeight.SemiBold),
    androidx.compose.ui.text.font.Font(R.font.lato_bold, androidx.compose.ui.text.font.FontWeight.Medium),
)
private val Serif = androidx.compose.ui.text.font.FontFamily(
    androidx.compose.ui.text.font.Font(R.font.ptserif_bold, androidx.compose.ui.text.font.FontWeight.Bold),
    androidx.compose.ui.text.font.Font(R.font.ptserif_bold, androidx.compose.ui.text.font.FontWeight.Normal),
)
private val AppType = androidx.compose.material3.Typography().let { t ->
    fun androidx.compose.ui.text.TextStyle.sans() = copy(fontFamily = Sans)
    fun androidx.compose.ui.text.TextStyle.serif() = copy(fontFamily = Serif, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
    t.copy(
        displayLarge = t.displayLarge.serif(), displayMedium = t.displayMedium.serif(), displaySmall = t.displaySmall.serif(),
        headlineLarge = t.headlineLarge.serif(), headlineMedium = t.headlineMedium.serif(), headlineSmall = t.headlineSmall.serif(),
        titleLarge = t.titleLarge.sans().copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold), titleMedium = t.titleMedium.sans(), titleSmall = t.titleSmall.sans(),
        bodyLarge = t.bodyLarge.sans(), bodyMedium = t.bodyMedium.sans(), bodySmall = t.bodySmall.sans(),
        labelLarge = t.labelLarge.sans(), labelMedium = t.labelMedium.sans(), labelSmall = t.labelSmall.sans(),
    )
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors, typography = AppType,
        shapes = androidx.compose.material3.Shapes(
            small = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
            medium = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
            large = androidx.compose.foundation.shape.RoundedCornerShape(24.dp),
        ), content = content)
}

@Composable
fun App(prefs: Prefs, granted: Boolean, recheck: () -> Unit, externalFile: MutableState<File?>,
        externalAudiobook: MutableState<File?> = mutableStateOf(null)) {
    val stack = remember { mutableStateListOf<Screen>(Screen.Home) }
    fun push(s: Screen) { stack.add(s) }
    fun pop() { if (stack.size > 1) stack.removeAt(stack.lastIndex) }

    LaunchedEffect(externalFile.value) {
        val f = externalFile.value ?: return@LaunchedEffect
        externalFile.value = null
        val inLibrary = f.absolutePath.startsWith(prefs.rootFolder.absolutePath)
        push(Screen.Viewer(f, saveTarget = if (inLibrary) f else File(prefs.rootFolder, f.name)))
    }

    LaunchedEffect(externalAudiobook.value) {
        val f = externalAudiobook.value ?: return@LaunchedEffect
        externalAudiobook.value = null
        if ((stack.last() as? Screen.Audiobook)?.folder != f) push(Screen.Audiobook(f))
    }

    BackHandler(enabled = stack.size > 1) { pop() }

    val top = stack.last()
    if (!granted && top !is Screen.Viewer) {
        PermissionScreen(recheck)
        return
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        when (top) {
            Screen.Home -> HomeScreen(
                prefs,
                onOpen = { push(Screen.Viewer(it)) },
                onEdit = { push(Screen.Editor(it, it)) },
                onSettings = { push(Screen.Settings) },
                onCreateAi = { push(Screen.Editor(it, it, ai = true)) },
                onPlayAudiobook = { push(Screen.Audiobook(it)) },
                onSearch = { push(Screen.Search) },
            )
            Screen.Search -> SearchScreen(prefs, onBack = ::pop, onOpen = { f, page -> push(Screen.Viewer(f, page = page)) })
            is Screen.Audiobook -> AudiobookPlayerScreen(top.folder, prefs, onBack = ::pop, onOpenPage = { f, page -> push(Screen.Viewer(f, page = page)) })
            Screen.Settings -> SettingsScreen(prefs, onBack = ::pop)
            is Screen.Viewer -> ViewerScreen(
                file = top.file, prefs = prefs, onBack = ::pop,
                onEdit = { push(Screen.Editor(top.file, top.saveTarget ?: top.file)) },
                onOpenOther = { f -> stack[stack.lastIndex] = Screen.Viewer(f) },
                ocrFolder = top.saveTarget?.parentFile, startPage = top.page,
            )
            is Screen.Editor -> EditorScreen(
                source = top.file, initialTarget = top.target, onClose = ::pop, prefs = prefs, startAi = top.ai,
            )
        }
    }
}

@Composable
fun PermissionScreen(recheck: () -> Unit) {
    val ctx = LocalContext.current
    val legacyLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { recheck() }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().systemBarsPadding().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(Icons.Default.FolderOpen, null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(24.dp))
            Text("Allow access to your files", style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            Spacer(Modifier.height(12.dp))
            Text(
                "PDF Folio needs \"All files access\" so it can show, edit and organise the PDFs " +
                    "in your Downloads folder or any other folder you choose.",
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(32.dp))
            Button(onClick = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val i = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                    runCatching { ctx.startActivity(i) }.onFailure {
                        ctx.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                } else {
                    legacyLauncher.launch(arrayOf(
                        Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    ))
                }
            }) { Text("Grant access") }
        }
    }
}
