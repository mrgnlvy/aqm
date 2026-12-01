package com.aqm.app.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aqm.app.R
import com.aqm.app.logic.Level

/** White card with the mockup's hairline border and 20 dp corners. */
@Composable
fun AqmCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    padding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(20.dp)
    var m = modifier.clip(shape).background(AqmColors.Card, shape).border(1.dp, AqmColors.Line, shape)
    if (onClick != null) m = m.clickable(onClick = onClick)
    Column(m.padding(padding), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
}

/** Small rounded label, e.g. "Fresh". */
@Composable
fun Pill(text: String, level: Level, modifier: Modifier = Modifier) {
    val (fg, bg) = levelColors(level)
    Text(
        text,
        style = ts(12, FontWeight.Bold, fg),
        modifier = modifier.background(bg, RoundedCornerShape(12.dp)).padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

@Composable
fun StatusDot(color: Color) {
    Box(Modifier.size(8.dp).background(color, CircleShape))
}

/** Grey section heading above a card ("How often"). */
@Composable
fun SectionLabel(text: String) {
    Text(text, style = ts(14, FontWeight.Bold, AqmColors.Muted), modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 8.dp))
}

/** The mockup's pill-shaped segmented control. */
@Composable
fun <T> Segmented(
    options: List<Pair<T, String>>,
    selected: T?,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Row(
        modifier
            .alpha(if (enabled) 1f else 0.5f)
            .background(AqmColors.Track, RoundedCornerShape(20.dp))
            .padding(3.dp),
    ) {
        options.forEach { (value, label) ->
            val sel = value == selected
            Box(
                Modifier
                    .weight(1f)
                    .heightIn(min = 36.dp)
                    .clip(RoundedCornerShape(17.dp))
                    .background(if (sel) AqmColors.Card else Color.Transparent, RoundedCornerShape(17.dp))
                    .selectable(selected = sel, enabled = enabled, role = Role.RadioButton, onClick = { onSelect(value) })
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    style = ts(13, if (sel) FontWeight.Bold else FontWeight.SemiBold, if (sel) AqmColors.Ink else AqmColors.Muted),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                )
            }
        }
    }
}

/** 8 dp progress bar; null fraction = indeterminate (time left unknown). */
@Composable
fun WarmBar(fraction: Float?, modifier: Modifier = Modifier) {
    if (fraction != null) {
        Canvas(modifier.fillMaxWidth().height(8.dp)) {
            val r = CornerRadius(size.height / 2, size.height / 2)
            drawRoundRect(AqmColors.Track, cornerRadius = r)
            drawRoundRect(AqmColors.Primary, size = Size(size.width * fraction.coerceIn(0f, 1f), size.height), cornerRadius = r)
        }
    } else {
        val t = rememberInfiniteTransition(label = "warm")
        val x by t.animateFloat(
            initialValue = -0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Restart),
            label = "warmX",
        )
        Canvas(modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))) {
            val r = CornerRadius(size.height / 2, size.height / 2)
            drawRoundRect(AqmColors.Track, cornerRadius = r)
            drawRoundRect(AqmColors.Primary, topLeft = Offset(size.width * x, 0f), size = Size(size.width * 0.35f, size.height), cornerRadius = r)
        }
    }
}

@Composable
fun PrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .clip(RoundedCornerShape(26.dp))
            .background(AqmColors.Primary, RoundedCornerShape(26.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = ts(16, FontWeight.Bold, Color.White))
    }
}

@Composable
fun OutlineButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(RoundedCornerShape(26.dp))
            .background(AqmColors.Card, RoundedCornerShape(26.dp))
            .border(1.5.dp, AqmColors.Primary, RoundedCornerShape(26.dp))
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = ts(16, FontWeight.Bold, AqmColors.Primary))
    }
}

/** Compact button used inside cards ("Connect", "Allow"). */
@Composable
fun SmallButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(AqmColors.Primary, RoundedCornerShape(22.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = ts(15, FontWeight.Bold, Color.White))
    }
}

/** 44 dp round white button holding an icon (settings, back). */
@Composable
fun CircleIconButton(iconRes: Int, description: String, onClick: () -> Unit, bordered: Boolean = true, iconSize: Dp = 20.dp) {
    var m = Modifier.size(44.dp).clip(CircleShape)
    if (bordered) m = m.background(AqmColors.Card, CircleShape).border(1.dp, AqmColors.Line, CircleShape)
    Box(m.clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(painterResource(iconRes), contentDescription = description, tint = AqmColors.Ink, modifier = Modifier.size(iconSize))
    }
}

@Composable
fun BackHeader(title: String, onBack: () -> Unit, trailing: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 16.dp, top = 20.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CircleIconButton(R.drawable.ic_back, "Back", onBack, bordered = false, iconSize = 22.dp)
        Text(title, style = ts(20, FontWeight.ExtraBold), modifier = Modifier.weight(1f))
        trailing()
    }
}

/** Battery outline with a fill proportional to [percent]; null = USB only (no battery). */
@Composable
fun BatteryChip(percent: Int?, usb: Boolean) {
    Row(
        Modifier
            .background(AqmColors.Card, RoundedCornerShape(20.dp))
            .border(1.dp, AqmColors.Line, RoundedCornerShape(20.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (percent != null) {
            Canvas(Modifier.size(width = 18.dp, height = 10.dp)) {
                val sw = 1.5.dp.toPx()
                val bodyW = size.width - 2.5.dp.toPx()
                drawRoundRect(AqmColors.Ink, topLeft = Offset(sw / 2, sw / 2), size = Size(bodyW - sw, size.height - sw), cornerRadius = CornerRadius(2.dp.toPx()), style = Stroke(sw))
                drawLine(AqmColors.Ink, Offset(size.width - sw / 2, size.height * 0.35f), Offset(size.width - sw / 2, size.height * 0.65f), strokeWidth = sw)
                val inner = 2.5.dp.toPx()
                val fill = (bodyW - 2 * inner) * (percent.coerceIn(0, 100) / 100f)
                drawRoundRect(
                    if (percent <= 15) AqmColors.PoorFg else AqmColors.Ink,
                    topLeft = Offset(inner, inner),
                    size = Size(fill.coerceAtLeast(1f), size.height - 2 * inner),
                    cornerRadius = CornerRadius(1.dp.toPx()),
                )
            }
            Text("$percent %", style = ts(13, FontWeight.SemiBold))
        }
        if (usb) {
            Icon(painterResource(R.drawable.ic_usb), contentDescription = null, tint = AqmColors.Ink, modifier = Modifier.size(16.dp))
            if (percent == null) Text("USB", style = ts(13, FontWeight.SemiBold))
        }
    }
}

/** A labelled switch row for the "Tell me when" card. */
@Composable
fun SwitchRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit, showDivider: Boolean, enabled: Boolean = true) {
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text, style = ts(15), modifier = Modifier.weight(1f))
            Switch(
                checked = checked,
                onCheckedChange = onChange,
                enabled = enabled,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = AqmColors.Primary,
                    uncheckedThumbColor = AqmColors.Muted,
                    uncheckedTrackColor = AqmColors.Track,
                    uncheckedBorderColor = AqmColors.Line,
                ),
            )
        }
        if (showDivider) Box(Modifier.fillMaxWidth().height(1.dp).background(AqmColors.Track))
    }
}

/** Label / value pair used in the Device card. */
@Composable
fun KeyValue(label: String, value: String, valueColor: Color = AqmColors.Ink, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = ts(13, color = AqmColors.Muted))
        Text(value, style = ts(13, FontWeight.Bold, valueColor))
    }
}
