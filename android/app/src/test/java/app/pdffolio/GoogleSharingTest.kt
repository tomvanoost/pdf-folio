package app.pdffolio

import android.content.Context
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class GoogleSharingTest {
    @get:Rule val compose = createComposeRule()
    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()

    /** Leave no signed-in account behind for other tests (the account lives in a singleton). */
    @org.junit.After fun signOut() {
        ctx.getSharedPreferences("google", Context.MODE_PRIVATE).edit().clear().commit()
        GoogleDrive.reloadForTest(ctx)
    }

    private fun setup(signedIn: Boolean): Prefs {
        PDFBoxResourceLoader.init(ctx); Fonts.init(ctx)
        val root = Files.createTempDirectory("Download").toFile()
        FileOps.createBlankPdf(root, "Contract 2026", PageSize.A4)
        val sp = ctx.getSharedPreferences("google", Context.MODE_PRIVATE).edit().clear()
        if (signedIn) sp.putString("email", "tom@example.com").putString("sharedList", """[
            {"id":"a1","name":"Holiday plan.pdf","modifiedTime":"2026-12-16T10:00:00Z","capabilities":{"canEdit":true},"owners":[{"displayName":"Anna","emailAddress":"anna@example.com"}]},
            {"id":"b2","name":"Club rules.pdf","modifiedTime":"2026-12-15T10:00:00Z","capabilities":{"canEdit":false},"owners":[{"displayName":"","emailAddress":"club@example.com"}]}]""")
            .putString("accountList", """[{"id":"c3","name":"Recipes.pdf","modifiedTime":"2026-12-16T09:00:00Z","size":"1234"}]""")
        sp.commit()
        GoogleDrive.reloadForTest(ctx)
        return Prefs(ctx).apply { rootFolder = root }
    }

    @Test fun sharedPdfsBar() {
        val prefs = setup(signedIn = true)
        assertEquals(2, GoogleDrive.shared().size)
        assertEquals(File(File(File(ctx.filesDir, "shared"), "a1"), "Holiday plan.pdf"), GoogleDrive.localFile(ctx, GoogleDrive.shared()[0]))
        compose.setContent { AppTheme { HomeScreen(prefs, {}, {}, {}) } }
        compose.waitForIdle(); Thread.sleep(1000); compose.waitForIdle()
        compose.onNodeWithText("Shared PDFs").assertExists()
        compose.onNodeWithText("From Anna").assertExists()
        compose.onNodeWithText("From club@example.com · view only").assertExists()
        compose.onNodeWithText("Account PDFs").assertExists()
        compose.onNodeWithText("Recipes").assertExists()
        compose.onNodeWithText("Tap to get it on this device").assertExists()
        compose.onRoot().captureRoboImage("build/screenshots/home-shared.png")
    }

    @Test fun noSharedBarWhenSignedOut() {
        val prefs = setup(signedIn = false)
        compose.setContent { AppTheme { HomeScreen(prefs, {}, {}, {}) } }
        compose.waitForIdle()
        compose.onNodeWithText("Shared PDFs").assertDoesNotExist()
    }

    @Test fun collaborateAsksToSignIn() {
        val prefs = setup(signedIn = false)
        compose.setContent { AppTheme { CollaborateDialog(File(prefs.rootFolder, "Contract 2026.pdf"), prefs, onDismiss = {}) } }
        compose.waitForIdle()
        compose.onNodeWithText("Sign in with Google").assertExists()
    }
}
