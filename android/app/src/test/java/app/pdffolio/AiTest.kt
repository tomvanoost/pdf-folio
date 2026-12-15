package app.pdffolio

import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AiTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    @Before fun setup() { PDFBoxResourceLoader.init(ctx); Fonts.init(ctx) }

    private val sample = """
    {"pageSize":"A4","font":"SANS","accentColor":"#1565C0","pageNumbers":true,"blocks":[
     {"type":"title","text":"Weekly Meal Plan"},
     {"type":"subtitle","text":"Healthy dinners for a busy week"},
     {"type":"heading","text":"Overview","level":1},
     {"type":"paragraph","text":"This plan keeps cooking under **30 minutes** a night. ${"Lorem ipsum dolor sit amet. ".repeat(30)}","align":"justify"},
     {"type":"bullets","items":["Shop on Sunday","Prep vegetables in advance","Cook double portions"]},
     {"type":"table","header":["Day","Dinner","Time"],"rows":[["Monday","Pasta pesto","20 min"],["Tuesday","Stir fry with tofu and lots of vegetables","25 min"],["Wednesday","Soup","30 min"]]},
     {"type":"box","title":"Tip","text":"Freeze leftovers for lunch."},
     {"type":"quote","text":"Eat food, not too much, mostly plants."},
     {"type":"divider"},
     {"type":"numbered","items":["One","Two"]},
     {"type":"pageBreak"},
     {"type":"heading","text":"Shopping list ✓","level":2},
     {"type":"paragraph","text":"Emoji 🍝 should not crash"}
    ]}""".trimIndent()

    @Test fun layoutRendersAllBlocks() {
        val out = File("build/ai-sample.pdf").absoluteFile
        AiLayout.render(ctx, JSONObject(sample), out)
        PDDocument.load(out).use { d ->
            assertEquals(2, d.numberOfPages)
            val t = PDFTextStripper().getText(d)
            listOf("Weekly Meal Plan", "Overview", "Shop on Sunday", "Tuesday", "Freeze leftovers", "Shopping list", "1 / 2").forEach {
                assertTrue("missing $it", t.contains(it))
            }
        }
    }

    @Test fun builtInKeyDecodes() {
        val key = System.getProperty("gemini.key")
        assumeTrue(!key.isNullOrBlank())
        assertEquals(key, Prefs.builtInKey)
        assertEquals(key, Prefs(ctx).aiKey)
    }

    @Test fun parsesFencedAnswer() {
        val (reply, doc) = Gemini.parse("```json\n{\"reply\":\"Hi\",\"document\":{\"blocks\":[]}}\n```")
        assertEquals("Hi", reply); assertTrue(doc.has("blocks"))
    }

    @Test fun liveGeminiFollowsInstructions() {
        val key = System.getProperty("gemini.key")
        assumeTrue("no key", !key.isNullOrBlank())
        val chat = mutableListOf(ChatMsg(true, "Maak een flyer voor een garage sale op zaterdag 20 december, Dorpsstraat 12 in Leiden, van 10 tot 15 uur."))
        var t0 = System.currentTimeMillis()
        val (r1, d1) = liveChat { Gemini.chat(key!!, Gemini.SMART, chat, null) }
        println("TURN1 ${System.currentTimeMillis() - t0}ms: $r1")
        AiLayout.render(ctx, d1, File("build/ai-t1.pdf").absoluteFile)
        chat += ChatMsg(false, r1); chat += ChatMsg(true, "Maak de titel heel groot, rood en gecentreerd.")
        t0 = System.currentTimeMillis()
        val (r2, d2) = liveChat { Gemini.chat(key, Gemini.SMART, chat, d1) }
        println("TURN2 ${System.currentTimeMillis() - t0}ms: $r2")
        AiLayout.render(ctx, d2, File("build/ai-t2.pdf").absoluteFile)
        val title = (0 until d2.getJSONArray("blocks").length()).map { d2.getJSONArray("blocks").getJSONObject(it) }.first { it.optString("type") in setOf("title", "banner") }
        println("TITLE: $title")
        assertTrue("title bigger", title.optDouble("size", 26.0) >= 36)
        assertEquals("center", title.optString("align"))
        chat += ChatMsg(false, r2); chat += ChatMsg(true, "Verander de dag naar zondag 21 december. Laat de rest hetzelfde.")
        val (r3, d3) = liveChat { Gemini.chat(key, Gemini.SMART, chat, d2) }
        println("TURN3: $r3")
        AiLayout.render(ctx, d3, File("build/ai-t3.pdf").absoluteFile)
        val txt = d3.toString().lowercase()
        assertTrue(txt.contains("zondag") && txt.contains("21"))
        assertEquals(d2.getJSONArray("blocks").length(), d3.getJSONArray("blocks").length())
        val title3 = (0 until d3.getJSONArray("blocks").length()).map { d3.getJSONArray("blocks").getJSONObject(it) }.first { it.optString("type") in setOf("title", "banner") }
        assertEquals("center", title3.optString("align"))
    }

    @Test fun aiLayoutStylesBannerCardsAndFitsOnePage() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(ctx); Fonts.init(ctx)
        val spec = org.json.JSONObject("""{"fitOnePage":true,"pageColor":"#1E1E1E","textColor":"#FFFFFF","blocks":[
          {"type":"banner","text":"Ethan wordt 13! 🎉","subtitle":"Lasergamen","background":"#222222","color":"#00BFFF","size":80},
          {"type":"box","title":"📅 Datum","text":"Zaterdag 10 januari","background":"#7928CA","color":"#FFFFFF","size":20},
          {"type":"cards","items":[{"title":"Wanneer","text":"14:00"},{"title":"Waar","text":"Utrecht"},{"title":"Eten","text":"Pizza"}]},
          {"type":"spacer","height":300},{"type":"checklist","items":["Sportschoenen","Drinkfles"]},
          {"type":"spacer","height":300},{"type":"signature","text":"Ethan"}]}""")
        val out = java.io.File(ctx.cacheDir, "fit.pdf")
        AiLayout.render(ctx, spec, out)
        com.tom_roush.pdfbox.pdmodel.PDDocument.load(out).use { d ->
            assertEquals(1, d.numberOfPages)
            val t = com.tom_roush.pdfbox.text.PDFTextStripper().getText(d)
            assertTrue(t.contains("Ethan wordt 13!")); assertFalse(t.contains("?"))
            assertTrue(t.contains("Sportschoenen"))
        }
    }

    @Test fun freeVoiceDownloadsAndUnpacks() {
        // downloads a free Piper voice from the sherpa-onnx GitHub releases and keeps only what the app needs
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        org.robolectric.util.ReflectionHelpers.setStaticField(android.os.Build::class.java, "SUPPORTED_ABIS", arrayOf("arm64-v8a"))
        val id = "nl_NL-pim-medium"
        var last = 0f
        NeuralTts.install(ctx, id) { last = it }
        assertTrue(NeuralTts.isInstalled(ctx, id))
        assertTrue(VoiceEngine.isInstalled(ctx))
        assertTrue(File(VoiceEngine.espeakDir(ctx), "nl_dict").exists()); assertFalse(File(VoiceEngine.espeakDir(ctx), "ru_dict").exists())
        assertEquals(1f, last)
        val dir = File(ctx.filesDir, "piper/$id")
        assertEquals(setOf("$id.onnx", "$id.onnx.json", "tokens.txt"), dir.list()!!.toSet())
        assertTrue(org.json.JSONObject(File(dir, "$id.onnx.json").readText()).getJSONObject("espeak").getString("voice").startsWith("nl"))
    }

    @Test fun everyFreeVoiceHasADefaultPerLanguage() {
        for (lang in listOf("nl", "en", "de", "fr", "es")) assertNotNull(NeuralTts.defaultFor(lang))
        assertNull(NeuralTts.defaultFor("ja"))
        assertEquals("nl_NL-pim-medium", NeuralTts.defaultFor("nl"))
    }

    /** Live calls depend on Google's free quota: skip, don't fail, when Google says it is busy or out of quota. */
    private fun <T> liveChat(f: () -> T): T = try { f() } catch (e: java.io.IOException) {
        org.junit.Assume.assumeFalse("Google busy/quota", e.message.orEmpty().contains("busy") || e.message.orEmpty().contains("quota")); throw e
    }
}
