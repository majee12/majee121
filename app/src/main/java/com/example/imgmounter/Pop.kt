package com.example.imgmounter

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** One set of corner radii for the whole app. Text fields and menus use extraSmall. */
val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(20.dp),
    small = RoundedCornerShape(20.dp),
    medium = RoundedCornerShape(24.dp),
    large = RoundedCornerShape(28.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

/** Springy "pop": shrinks while pressed and bounces back. It only watches touches, so clicks work as before. */
fun Modifier.pop(): Modifier = composed {
    var down by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        if (down) 0.9f else 1f,
        spring(dampingRatio = Spring.DampingRatioHighBouncy, stiffness = Spring.StiffnessMedium), label = "pop"
    )
    graphicsLayer { scaleX = scale; scaleY = scale }.pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            down = true
            waitForUpOrCancellation(PointerEventPass.Initial)
            down = false
        }
    }
}

/** A choice button: a full pill that fills with color and turns bold when selected. */
@Composable
fun PopChip(isOn: Boolean, onClick: () -> Unit, label: @Composable () -> Unit, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val back by animateColorAsState(if (isOn) cs.primary else cs.surfaceContainerHighest, label = "chip")
    Surface(
        onClick = onClick, shape = CircleShape, color = back,
        contentColor = if (isOn) cs.onPrimary else cs.onSurface,
        modifier = modifier.pop().semantics { selected = isOn }
    ) {
        Box(Modifier.heightIn(min = 40.dp).padding(horizontal = 18.dp), contentAlignment = Alignment.Center) {
            ProvideTextStyle(
                MaterialTheme.typography.labelLarge.copy(fontWeight = if (isOn) FontWeight.Bold else FontWeight.Medium)
            ) { label() }
        }
    }
}
