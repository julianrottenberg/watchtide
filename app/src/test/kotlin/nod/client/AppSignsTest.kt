package nod.client

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.vector.PathParser
import androidx.test.core.app.ApplicationProvider
import java.io.File
import nod.client.logic.AppSigns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppSignsTest {
    private val signs = AppSigns(
        ApplicationProvider.getApplicationContext<android.content.Context>().resources.openRawResource(R.raw.app_signs)
            .bufferedReader().use { it.readText() },
    )

    @Test
    fun anAppIsFoundByItsShortName() {
        for (slug in listOf("gmail", "slack", "github", "github_mcp", "google_maps", "googlecalendar", "_1password")) {
            assertNotNull(slug, signs.of(slug))
        }
        assertEquals(signs.of("notion"), signs.of("notion_mcp"))
    }

    @Test
    fun anAppThatOnlySharesANameWithASignHasNone() {
        for (slug in listOf("", "_mcp", "mcp", "git-hub", "GitHub", "g_mail", "s_l_a_c_k", "googlemaps", "git.hub", "g mail", "gmail/", "gm\u0430il", "my_mail", "github-login", "fathom", "polygon", "ada", "dart", "hive", "stellar_mcp")) {
            assertNull(slug, signs.of(slug))
        }
    }

    @Test
    fun aPaleSignTurnsDarkOnItsOwnColour() {
        assertNotNull(signs.of("snapchat")!!.pale)
        assertNull(signs.of("github")!!.pale)
        assertNull("more than one colour", signs.of("gmail")!!.pale)
    }

    /** Every sign can be drawn and lies in its box. The sheet is for a look at all of them. */
    @Test
    fun everySignCanBeDrawn() {
        val side = 64
        val sheet = Bitmap.createBitmap(side * 20, side * (signs.names.size / 20 + 1), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheet)
        canvas.drawColor(Color.WHITE)
        signs.names.sorted().forEachIndexed { number, name ->
            val sign = signs.of(name)!!
            val (left, top, width, height) = sign.box
            val factor = (side - 16) / maxOf(width, height)
            canvas.save()
            canvas.translate(8f + number % 20 * side, 8f + number / 20 * side)
            canvas.scale(factor, factor)
            canvas.translate(-left, -top)
            for (part in sign.paths) {
                val path = PathParser().parsePathString(part.outline).toPath()
                val bounds = path.getBounds()
                assertTrue("$name is empty", bounds.width > 0 && bounds.height > 0)
                // The bounds take in the points that only bend a curve.
                val slack = maxOf(width, height) * 0.15f
                assertTrue(
                    "$name leaves its box: $bounds",
                    bounds.left >= left - slack && bounds.top >= top - slack &&
                        bounds.right <= left + width + slack && bounds.bottom <= top + height + slack,
                )
                canvas.drawPath(path.asAndroidPath(), Paint(Paint.ANTI_ALIAS_FLAG).apply { color = part.color })
            }
            canvas.restore()
        }
        val file = File("build/screens/app-signs.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { sheet.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
