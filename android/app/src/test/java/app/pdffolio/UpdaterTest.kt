package app.pdffolio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UpdaterTest {
    @Test fun comparesVersions() {
        assertTrue(Updater.newer("1.13.1", "1.13"))
        assertTrue(Updater.newer("1.14", "1.13.1"))
        assertTrue(Updater.newer("1.10", "1.9.3"))
        assertTrue(Updater.newer("v2.0", "1.99"))
        assertFalse(Updater.newer("1.13", "1.13"))
        assertFalse(Updater.newer("1.12.1", "1.13"))
    }

    @Test fun picksNewestAndroidReleaseNotWindows() {
        val json = javaClass.getResourceAsStream("/releases.json")!!.bufferedReader().readText()
        val r = Updater.pickLatest(json)!!
        assertEquals("1.13.1", r.version)
        assertTrue(r.apkUrl.endsWith("PDF-Folio-1.13.1.apk"))
        assertTrue(r.size > 1_000_000)
    }

    @Test fun ignoresReleasesWithoutApk() {
        val json = """[{"tag_name":"windows-v9.0","assets":[{"name":"a.exe","browser_download_url":"x"}]},
            {"tag_name":"v9.1","assets":[]},
            {"tag_name":"v1.2","assets":[{"name":"PDF-Folio-1.2.apk","browser_download_url":"u","size":5}]}]"""
        assertEquals("1.2", Updater.pickLatest(json)!!.version)
    }
}
