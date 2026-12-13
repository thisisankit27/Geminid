package com.geminid.hunter.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val p = LocalPalette.current
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(p.surface)
            .border(1.dp, p.outline, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) { content() }
}

@Composable
fun SectionLabel(text: String) {
    Text(text.uppercase(), color = LocalPalette.current.textDim, fontSize = 11.sp, letterSpacing = 1.4.sp, fontWeight = FontWeight.Medium)
}

@Composable
fun Note(text: String, color: Color = LocalPalette.current.textDim) {
    Text(text, color = color, fontSize = 12.sp, lineHeight = 16.sp)
}

/** A large stepper: [-] value [+], for use with gloves in the dark. */
@Composable
fun <T> Stepper(
    label: String,
    values: List<T>,
    current: T,
    format: (T) -> String,
    onChange: (T) -> Unit,
    enabled: Boolean = true,
) {
    val p = LocalPalette.current
    val idx = values.indexOf(current).let { if (it < 0) values.indexOfFirst { v -> format(v) == format(current) } else it }
    Column {
        SectionLabel(label)
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            StepButton("−", enabled && idx > 0) { onChange(values[idx - 1]) }
            Text(
                if (idx >= 0) format(values[idx]) else format(current),
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Center,
                color = if (enabled) p.text else p.textDim,
                fontSize = 22.sp,
                fontFamily = Mono,
                fontWeight = FontWeight.SemiBold,
            )
            StepButton("+", enabled && idx in 0 until values.lastIndex) { onChange(values[idx + 1]) }
        }
    }
}

@Composable
private fun StepButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    val p = LocalPalette.current
    Box(
        Modifier
            .size(56.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (enabled) p.surfaceHigh else p.background)
            .border(1.dp, p.outline, RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, fontSize = 26.sp, color = if (enabled) p.accent else p.textDim)
    }
}

@Composable
fun <T> Segmented(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit, enabled: Boolean = true) {
    val p = LocalPalette.current
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        options.forEach { o ->
            val sel = o == selected
            Box(
                Modifier
                    .weight(1f)
                    .height(48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (sel) p.accentDim else p.surfaceHigh)
                    .border(1.dp, if (sel) p.accent else p.outline, RoundedCornerShape(12.dp))
                    .clickable(enabled = enabled) { onSelect(o) },
                contentAlignment = Alignment.Center,
            ) {
                Text(label(o), color = if (sel) p.text else p.textDim, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal)
            }
        }
    }
}

@Composable
fun StatusChip(label: String, value: String, color: Color = LocalPalette.current.text, modifier: Modifier = Modifier) {
    val p = LocalPalette.current
    Column(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .background(p.surface)
            .border(1.dp, p.outline, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(label.uppercase(), color = p.textDim, fontSize = 9.sp, letterSpacing = 1.sp)
        Text(value, color = color, fontSize = 13.sp, fontFamily = Mono)
    }
}

@Composable
fun BigStat(label: String, value: String, modifier: Modifier = Modifier, color: Color = LocalPalette.current.text) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = color, fontSize = 30.sp, fontFamily = Mono, fontWeight = FontWeight.SemiBold)
        Text(label.uppercase(), color = LocalPalette.current.textDim, fontSize = 10.sp, letterSpacing = 1.2.sp)
    }
}

@Composable
fun BigButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, danger: Boolean = false, filled: Boolean = true, enabled: Boolean = true) {
    val p = LocalPalette.current
    val color = if (danger) p.danger else p.accent
    Box(
        modifier
            .height(64.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (filled && enabled) color.copy(alpha = 0.22f) else p.surface)
            .border(BorderStroke(1.5.dp, if (enabled) color else p.outline), RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (enabled) color else p.textDim, fontSize = 18.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
    }
}

@Composable
fun SmallButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val p = LocalPalette.current
    OutlinedButton(
        onClick = onClick,
        modifier = modifier,
        border = BorderStroke(1.dp, p.outline),
        shape = RoundedCornerShape(10.dp),
    ) { Text(text, color = p.accent, fontSize = 13.sp) }
}

@Composable
fun Spacer8() = Spacer(Modifier.width(8.dp))
