package nod.client.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentDataType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDataType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import nod.client.R
import nod.client.logic.DrawnSign
import nod.client.logic.FaceMood
import nod.client.ui.components.EmptyPage
import nod.client.ui.components.MainButton
import nod.client.ui.components.PageBar
import nod.client.ui.components.Panel
import nod.client.ui.components.sideSpace

/** The frame of every setup page. */
@Composable
internal fun SetupFrame(
    controller: NodController,
    title: String,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0),
        topBar = { PageBar(title, stringResource(R.string.back), controller::back, actions = actions) },
        snackbarHost = { NoticeHost(controller) },
        content = content,
    )
}

/** A page that is one column: forms and short lists. The keyboard never covers the field in use. */
@Composable
internal fun SetupColumn(padding: PaddingValues, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(start = sideSpace(14.dp), end = sideSpace(14.dp), bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

/** The room a list leaves around its rows, with the last one above the navigation bar. */
@Composable
internal fun listSpace(): PaddingValues {
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    return PaddingValues(start = sideSpace(14.dp), end = sideSpace(14.dp), top = 4.dp, bottom = 24.dp + bottom)
}

/** Waits for a page from Nod, says what went wrong, or shows it. What is there stays while it is read again. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun <T : Any> DeskBody(
    desk: Desk<T>,
    modifier: Modifier = Modifier,
    onRefresh: () -> Unit = desk::refresh,
    content: @Composable (T) -> Unit,
) {
    val data = desk.data
    val error = desk.error
    when {
        data != null -> PullToRefreshBox(
            isRefreshing = desk.loading && desk.busy.isEmpty() && pulled(desk),
            onRefresh = onRefresh,
            modifier = modifier.fillMaxSize(),
        ) {
            Column {
                if (error != null) {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = sideSpace(18.dp), vertical = 6.dp),
                    )
                }
                content(data)
            }
        }
        error != null -> EmptyPage(FaceMood.FAILED, stringResource(R.string.setup_not_loaded), error, modifier) {
            MainButton(stringResource(R.string.retry), onClick = onRefresh, busy = desk.loading)
        }
        else -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
    }
}

/** The first reading after the page opens happens without a sign. */
@Composable
private fun pulled(desk: Desk<*>): Boolean {
    var settled by remember(desk) { mutableStateOf(false) }
    LaunchedEffect(desk, desk.loading) { if (!desk.loading) settled = true }
    return settled
}

/**
 * The sign of an app: the one that comes with this app, else a picture from the Nod server, else its first letter.
 * [account] is the connection Nod may have found a picture for.
 */
@Composable
internal fun AppSign(
    controller: NodController,
    slug: String,
    name: String,
    logo: String,
    size: Dp,
    shape: Shape = MaterialTheme.shapes.small,
    account: String? = null,
) {
    val signs by produceState(controller.appSigns.takeIf { it.isInitialized() }?.value) {
        if (value == null) value = withContext(Dispatchers.IO) { controller.appSigns.value }
    }
    val known = signs ?: return Spacer(Modifier.size(size))
    val drawn = remember(known, slug) { known.of(slug) }
    if (drawn != null) {
        DrawnAppSign(drawn, size, shape)
        return
    }
    var picture by remember(logo, account) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(logo, account) { picture = controller.loadSign(logo, account) }
    val shown = picture
    Box(
        modifier = Modifier
            .size(size)
            .clip(shape)
            .background(if (shown == null) MaterialTheme.colorScheme.secondaryContainer else Color.White),
        contentAlignment = Alignment.Center,
    ) {
        if (shown != null) {
            Image(shown.asImageBitmap(), contentDescription = null, modifier = Modifier.size(size * 0.66f))
        } else {
            Text(
                text = name.firstOrNull { it.isLetterOrDigit() }?.uppercase().orEmpty(),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

@Composable
private fun DrawnAppSign(sign: DrawnSign, size: Dp, shape: Shape) {
    val paths = remember(sign) { sign.paths.map { Color(it.color) to PathParser().parsePathString(it.outline).toPath() } }
    val pale = sign.pale
    Canvas(Modifier.size(size).clip(shape).background(if (pale == null) Color.White else Color(pale))) {
        val (left, top, width, height) = sign.box
        val factor = this.size.minDimension * SIGN_PART / maxOf(width, height)
        withTransform({
            translate((this@Canvas.size.width - width * factor) / 2, (this@Canvas.size.height - height * factor) / 2)
            scale(factor, factor, Offset.Zero)
            translate(-left, -top)
        }) {
            for ((color, path) in paths) drawPath(path, if (pale == null) color else Color.Black)
        }
    }
}

/** How much of its tile a sign fills. */
private const val SIGN_PART = 0.62f

/** Everything about one entry, and what can be done with it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EntrySheet(onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(onDismissRequest = onClose, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 20.dp), content = content)
    }
}

/** The text at the top of an [EntrySheet], in line with the words of its menu. */
@Composable
internal fun SheetText(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        content = content,
    )
}

/** A field for one line that is no secret. */
@Composable
internal fun PlainField(
    value: String,
    label: String,
    modifier: Modifier = Modifier,
    hint: String = "",
    problem: String? = null,
    keyboard: KeyboardOptions = KeyboardOptions.Default,
    enabled: Boolean = true,
    onChange: (String) -> Unit,
) {
    val line = problem ?: hint
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        supportingText = if (line.isBlank()) null else ({ Text(line) }),
        isError = problem != null,
        enabled = enabled,
        singleLine = true,
        shape = MaterialTheme.shapes.medium,
        keyboardOptions = keyboard,
        modifier = modifier.fillMaxWidth().semantics { contentDataType = ContentDataType.None },
    )
}

/** One sentence that matters before the owner goes on. */
@Composable
internal fun NotePanel(text: String, modifier: Modifier = Modifier, end: @Composable () -> Unit = {}) {
    Panel(modifier, color = MaterialTheme.colorScheme.surfaceContainerHigh, padding = PaddingValues(start = 16.dp, end = 8.dp)) {
        Row(Modifier.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f).padding(vertical = 12.dp))
            end()
        }
    }
}
