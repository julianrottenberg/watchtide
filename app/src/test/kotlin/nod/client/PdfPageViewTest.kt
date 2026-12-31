package nod.client

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import java.io.File
import nod.client.ui.PdfPageView
import nod.client.ui.theme.NodTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The page of a PDF with its buttons. What draws the page runs only on a device. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class PdfPageViewTest {
    @get:Rule(order = 0)
    val permission = object : ExternalResource() {
        override fun before() =
            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.HIDE_OVERLAY_WINDOWS)
    }

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<MainActivity>()

    private var index by mutableIntStateOf(0)

    @Test
    fun theButtonsTurnThePages() {
        val page = Bitmap.createBitmap(595, 842, Bitmap.Config.ARGB_8888)
        Canvas(page).apply {
            drawColor(Color.WHITE)
            val ink = Paint().apply { textSize = 18f }
            repeat(30) { drawText("Line ${it + 1} of a plan for the garden", 60f, 80f + it * 24, ink) }
        }
        compose.runOnUiThread {
            compose.activity.setContent {
                NodTheme {
                    Surface(color = MaterialTheme.colorScheme.background) {
                        Column(Modifier.padding(16.dp)) { PdfPageView(page, index, count = 2) { index = it } }
                    }
                }
            }
        }
        compose.onNodeWithText("Page 1 of 2").assertIsDisplayed()
        compose.onNodeWithContentDescription("Previous page").assertIsNotEnabled()
        val file = File("build/screens/pdf-page.png").apply { parentFile?.mkdirs() }
        file.outputStream().use { compose.onNode(isRoot()).captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        compose.onNodeWithContentDescription("Next page").performClick()
        compose.onNodeWithText("Page 2 of 2").assertIsDisplayed()
        compose.onNodeWithContentDescription("Next page").assertIsNotEnabled()
        assertEquals(1, index)
    }
}
