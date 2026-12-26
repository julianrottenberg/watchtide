package nod.client.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import nod.client.logic.SwipeReplyLogic

/** [short] stands in the small gap that opens, [label] is what TalkBack says. */
internal class SwipeAction(@param:DrawableRes val icon: Int, val short: String, val label: String, val run: () -> Unit)

/**
 * A row that does one thing when it is swiped to the right and another when it is swiped to the left, and
 * then slides back. [content] puts the modifier on what can be tapped, so TalkBack offers both there.
 */
@Composable
internal fun SwipeRow(right: SwipeAction?, left: SwipeAction?, shape: Shape, content: @Composable (Modifier) -> Unit) {
    val density = LocalDensity.current
    val trigger = with(density) { TRIGGER.toPx() }
    val most = with(density) { MOST.toPx() }
    val haptic = LocalHapticFeedback.current
    val toRight = rememberUpdatedState(right)
    val toLeft = rememberUpdatedState(left)
    val offset = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    /** 1 when letting go does what stands on the left side of the row, -1 for the other, 0 for nothing. */
    var armed by remember { mutableIntStateOf(0) }
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.pointerInput(Unit) {
            detectHorizontalDragGestures(
                onDragEnd = {
                    val chosen = when (armed) {
                        1 -> toRight.value
                        -1 -> toLeft.value
                        else -> null
                    }
                    armed = 0
                    scope.launch { offset.animateTo(0f) }
                    chosen?.run?.invoke()
                },
                onDragCancel = {
                    armed = 0
                    scope.launch { offset.animateTo(0f) }
                },
            ) { change, delta ->
                val next = SwipeReplyLogic.nextBoth(offset.value, delta, trigger, most, toRight.value != null, toLeft.value != null)
                if (next == offset.value) return@detectHorizontalDragGestures
                change.consume()
                scope.launch { offset.snapTo(next) }
                val now = if (next >= trigger) 1 else if (next <= -trigger) -1 else 0
                if (now != 0 && armed == 0) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                armed = now
            }
        },
    ) {
        val shown = if (offset.value > 0f) right else if (offset.value < 0f) left else null
        if (shown != null) {
            val ready = armed != 0
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(if (ready) colors.primary else colors.secondaryContainer, shape)
                    .clearAndSetSemantics { },
                contentAlignment = if (offset.value > 0f) Alignment.CenterStart else Alignment.CenterEnd,
            ) {
                val tint = if (ready) colors.onPrimary else colors.onSecondaryContainer
                Column(
                    modifier = Modifier.width(GAP).alpha(SwipeReplyLogic.sign(kotlin.math.abs(offset.value), trigger)),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Icon(painterResource(shown.icon), contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
                    Text(shown.short, style = MaterialTheme.typography.labelMedium, color = tint, maxLines = 1, softWrap = false)
                }
            }
        }
        Box(Modifier.offset { IntOffset(offset.value.roundToInt(), 0) }) {
            content(
                Modifier.semantics {
                    customActions = listOfNotNull(right, left).map { action -> CustomAccessibilityAction(action.label) { action.run(); true } }
                },
            )
        }
    }
}

private val TRIGGER = 88.dp
private val MOST = 148.dp

/** About as wide as the gap is when a finger stops pulling. */
private val GAP = 112.dp
