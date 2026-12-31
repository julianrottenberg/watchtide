package nod.client.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collectLatest
import nod.client.R
import nod.client.model.Artifact
import nod.client.pdf.PdfFile
import nod.client.pdf.PdfPages
import nod.client.ui.components.BarIcon
import nod.client.ui.components.Panel
import nod.client.ui.components.QuietButton

/** A PDF up to this size can be read in the app. A larger one is saved and opened elsewhere. */
internal const val MAX_PDF_BYTES = 20L * 1024 * 1024

/** Wide enough to read small print after a tap. */
private const val DRAWN_WIDTH = 1_600

/** The pages of a PDF, one at a time. A process without any rights draws them (CON-6). */
@Composable
internal fun PdfPreview(controller: NodController, artifact: Artifact) {
    val context = LocalContext.current.applicationContext
    var count by remember(artifact.id) { mutableIntStateOf(0) }
    var index by rememberSaveable(artifact.id) { mutableIntStateOf(0) }
    var page by remember(artifact.id) { mutableStateOf<Bitmap?>(null) }
    var failure by remember(artifact.id) { mutableStateOf<String?>(null) }
    var unread by remember(artifact.id) { mutableStateOf(false) }
    var attempt by remember(artifact.id) { mutableIntStateOf(0) }
    LaunchedEffect(artifact.id, attempt) {
        if (controller.sampleMode) return@LaunchedEffect
        failure = null
        unread = false
        val file = PdfFile()
        val pages = PdfPages(context)
        try {
            controller.library.downloadPdf(artifact, file, MAX_PDF_BYTES).onFailure {
                failure = it.message.orEmpty()
                return@LaunchedEffect
            }
            count = pages.open(file) ?: 0
            unread = count == 0
            if (unread) return@LaunchedEffect
            snapshotFlow { index.coerceIn(0, count - 1) }.collectLatest { wanted ->
                val drawn = pages.page(wanted, DRAWN_WIDTH)
                if (drawn == null) unread = true else page = drawn
            }
        } finally {
            pages.close()
            file.close()
        }
    }
    val shown = page
    when {
        failure != null -> Panel {
            Text(failure.orEmpty().ifBlank { stringResource(R.string.attachment_load_failed) }, style = MaterialTheme.typography.bodyMedium)
            QuietButton(stringResource(R.string.retry), onClick = { attempt++ }, flush = true)
        }
        unread -> Panel { Text(stringResource(R.string.files_no_preview), style = MaterialTheme.typography.bodyMedium) }
        shown == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        else -> PdfPageView(shown, index.coerceIn(0, count - 1), count) { index = it }
    }
}

@Composable
internal fun PdfPageView(page: Bitmap, index: Int, count: Int, onPage: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val place = stringResource(R.string.pdf_page, index + 1, count)
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Image(
            bitmap = remember(page) { page.asImageBitmap() },
            contentDescription = place,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .heightIn(max = 440.dp)
                .clip(MaterialTheme.shapes.small)
                .clickable(onClickLabel = stringResource(R.string.attachment_view_fullscreen)) { open = true },
        )
        if (count > 1) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BarIcon(
                    icon = R.drawable.ic_chevron_right,
                    label = stringResource(R.string.pdf_back),
                    onClick = { onPage(index - 1) },
                    modifier = Modifier.rotate(180f),
                    enabled = index > 0,
                )
                Text(
                    text = place,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                )
                BarIcon(
                    icon = R.drawable.ic_chevron_right,
                    label = stringResource(R.string.pdf_next),
                    onClick = { onPage(index + 1) },
                    enabled = index < count - 1,
                )
            }
        }
    }
    if (open) FullScreenPicture(page, place) { open = false }
}
