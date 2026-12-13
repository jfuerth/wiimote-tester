package io.github.jfuerth.wiimotetester.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.jfuerth.wiimotetester.ACCEL_TEST_G
import io.github.jfuerth.wiimotetester.BUTTONS
import io.github.jfuerth.wiimotetester.GYRO_TEST_DPS
import io.github.jfuerth.wiimotetester.Link
import io.github.jfuerth.wiimotetester.TesterState
import io.github.jfuerth.wiimotetester.TesterViewModel
import java.util.Locale

@Composable
fun TesterScreen(vm: TesterViewModel) {
    val s by vm.state.collectAsStateWithLifecycle()
    Scaffold { insets ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 12.dp, end = 12.dp,
                top = insets.calculateTopPadding() + 8.dp,
                bottom = insets.calculateBottomPadding() + 16.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val wide = Modifier.widthIn(max = 640.dp).fillMaxWidth()
            item { Header(s, vm, wide) }
            item { VerdictCard(s, wide) }
            if (s.connected) {
                item { RemoteCard(s, wide) }
                item { ButtonsCard(s, wide) }
                item { AccelCard(s, wide) }
                if (s.gyroRaw != null) item { GyroCard(s, vm, wide) }
                if (s.nunchuk != null || (s.extRaw != null && !s.info.mpActive)) item { ExtensionCard(s, wide) }
                item { IrCard(s, wide) }
                item { ChecklistCard(s, vm, wide) }
                item { ControlsCard(s, vm, wide) }
            }
            if (s.link == Link.OPEN) item { DongleCard(s, vm, wide) }
            item { LogCard(s, wide) }
        }
    }
}

// ------------------------------------------------------------------ pieces

@Composable
private fun Header(s: TesterState, vm: TesterViewModel, modifier: Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Wiimote Tester", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            val dongle = when (s.link) {
                Link.NO_DONGLE -> "No dongle"
                Link.NEEDS_PERMISSION -> "Dongle: waiting for USB permission"
                Link.ERROR -> "Dongle: error"
                Link.OPEN -> buildString {
                    append("Dongle: ").append(s.dongle.ifEmpty { "starting" })
                    if (s.fw.isNotEmpty()) append(" · fw ").append(s.fw)
                }
            }
            Text(dongle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (s.link == Link.ERROR || s.link == Link.NEEDS_PERMISSION) {
            TextButton(onClick = vm::reconnect) { Text("Retry") }
        }
    }
}

@Composable
private fun VerdictCard(s: TesterState, modifier: Modifier) {
    val c = LocalStatusColors.current.of(s.verdict.tone)
    Card(modifier, colors = CardDefaults.cardColors(containerColor = c.container, contentColor = c.content)) {
        Text(
            s.verdict.text,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun Section(title: String, modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(modifier) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            content()
        }
    }
}

@Composable
private fun Label(text: String, modifier: Modifier = Modifier, mono: Boolean = false, color: Color = Color.Unspecified) {
    Text(
        text,
        modifier = modifier,
        style = MaterialTheme.typography.bodyMedium,
        fontFamily = if (mono) FontFamily.Monospace else null,
        color = color,
    )
}

@Composable
private fun RemoteCard(s: TesterState, modifier: Modifier) {
    Section(s.modelName, modifier) {
        Label("${s.info.addr}   “${s.info.name}”", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Label("Battery", Modifier.width(72.dp))
            val pct = s.batteryPct
            if (pct != null) {
                LinearProgressIndicator(
                    progress = { pct / 100f },
                    modifier = Modifier.weight(1f).height(8.dp),
                    color = if (s.batteryLow || pct < 25) LocalStatusColors.current.bad.content
                    else MaterialTheme.colorScheme.primary,
                )
                Label("  $pct%" + if (s.batteryLow) " LOW" else "")
            } else {
                Label("?")
            }
        }
        val ext = when {
            s.info.extType.isNotEmpty() -> s.info.extType
            s.info.ext -> "?"
            else -> "none"
        }
        val mp = when {
            s.info.mpActive -> "active"
            s.info.mpPresent -> "present"
            s.info.ready -> "not found"
            else -> "checking…"
        }
        Label("MotionPlus: $mp" + if (s.info.mpId.isNotEmpty()) "  (id ${s.info.mpId})" else "")
        Label("Extension: $ext" + if (s.info.extId.isNotEmpty()) "  (${s.info.extId})" else "")
        Label(String.format(Locale.US, "%.0f reports/s", s.rate), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ButtonsCard(s: TesterState, modifier: Modifier) {
    val bits = BUTTONS.toMap()
    @Composable
    fun Key(name: String, label: String = name, round: Boolean = false, w: Dp = 52.dp) {
        val bit = bits.getValue(name)
        val pressed = s.buttons and bit != 0
        val seen = s.seenButtons and bit != 0
        val pass = LocalStatusColors.current.pass
        val shape = if (round) CircleShape else RoundedCornerShape(8.dp)
        val bg = when {
            pressed -> MaterialTheme.colorScheme.primary
            seen -> pass.copy(alpha = 0.18f)
            else -> Color.Transparent
        }
        val fg = when {
            pressed -> MaterialTheme.colorScheme.onPrimary
            seen -> pass
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
        Box(
            Modifier.padding(3.dp).size(w, 40.dp)
                .background(bg, shape)
                .border(BorderStroke(1.5.dp, if (seen || pressed) fg else MaterialTheme.colorScheme.outline), shape),
            contentAlignment = Alignment.Center,
        ) {
            Text(label, color = fg, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        }
    }

    Section("Buttons: press every one", modifier) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Key("Up", "▲")
            Row { Key("Left", "◀"); Spacer(Modifier.width(52.dp)); Key("Right", "▶") }
            Key("Down", "▼")
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Key("A", round = true, w = 48.dp)
                Spacer(Modifier.width(12.dp))
                Key("B", "B (trigger)", w = 100.dp)
            }
            Spacer(Modifier.height(6.dp))
            Row { Key("-", "−", round = true, w = 40.dp); Key("Home", "⌂", round = true, w = 40.dp); Key("+", round = true, w = 40.dp) }
            Spacer(Modifier.height(6.dp))
            Key("1", round = true, w = 40.dp)
            Key("2", round = true, w = 40.dp)
        }
    }
}

@Composable
private fun AccelCard(s: TesterState, modifier: Modifier) {
    Section("Accelerometer: point each end up and down", modifier) {
        val g = s.accelG
        if (g == null) {
            Label(s.accelRaw?.let { "raw $it (no calibration yet)" } ?: "waiting…")
            return@Section
        }
        listOf("X", "Y", "Z").forEachIndexed { i, axis ->
            val ok = s.accelMin[i] < -ACCEL_TEST_G && s.accelMax[i] > ACCEL_TEST_G
            AxisRow(
                axis, String.format(Locale.US, "%+5.2f g", g[i]), g[i], 3f,
                s.accelMin[i].takeIf { it < 9f }, s.accelMax[i].takeIf { it > -9f },
                marks = listOf(-1f, 1f), ok = ok,
            )
        }
    }
}

@Composable
private fun GyroCard(s: TesterState, vm: TesterViewModel, modifier: Modifier) {
    Section("MotionPlus gyro: rotate around each axis", modifier) {
        if (s.gyroCalibrating) {
            Label("Hold the remote still: measuring the gyro's zero point…", color = LocalStatusColors.current.warn.content)
        } else {
            listOf("Yaw", "Roll", "Pitch").forEachIndexed { i, axis ->
                val ok = s.gyroMin[i] < -GYRO_TEST_DPS && s.gyroMax[i] > GYRO_TEST_DPS
                AxisRow(
                    axis, String.format(Locale.US, "%+5.0f°/s", s.gyroDps[i]), s.gyroDps[i], 720f,
                    s.gyroMin[i], s.gyroMax[i], marks = listOf(-GYRO_TEST_DPS, GYRO_TEST_DPS), ok = ok,
                    tag = if (s.gyroSlow.getOrElse(i) { true }) "" else "FAST",
                )
            }
            s.gyroRaw?.let { Label("raw ${it.joinToString(" ")}", mono = true, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        if (s.mpExtensionPlugged) Label("An extension is plugged into the MotionPlus (re-detect to read it)")
        OutlinedButton(onClick = vm::zeroGyro) { Text("Re-zero (hold still)") }
    }
}

/** One axis: name, value text, and a bar centred on zero showing value and the range seen so far. */
@Composable
private fun AxisRow(
    name: String, valueText: String, value: Float, range: Float,
    seenMin: Float?, seenMax: Float?, marks: List<Float>, ok: Boolean,
    /** Short label after the value, in a slot that is always reserved when not null. */
    tag: String? = null,
) {
    val pass = LocalStatusColors.current.pass
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            (if (ok) "✓ " else "") + name,
            modifier = Modifier.width(64.dp),
            color = if (ok) pass else Color.Unspecified,
            fontWeight = FontWeight.Bold,
        )
        CenterBar(value, range, seenMin, seenMax, marks, Modifier.weight(1f).height(18.dp))
        Text(
            valueText, modifier = Modifier.width(96.dp), textAlign = TextAlign.End,
            fontFamily = FontFamily.Monospace, fontSize = 13.sp, maxLines = 1, softWrap = false,
        )
        if (tag != null) {
            Text(
                tag, modifier = Modifier.width(44.dp), textAlign = TextAlign.End,
                fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false,
                color = LocalStatusColors.current.warn.content,
            )
        }
    }
}

@Composable
private fun CenterBar(value: Float, range: Float, seenMin: Float?, seenMax: Float?, marks: List<Float>, modifier: Modifier) {
    val track = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)
    val seen = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.35f)
    val fill = MaterialTheme.colorScheme.primary
    val tick = MaterialTheme.colorScheme.outline
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        fun x(v: Float) = (v.coerceIn(-range, range) / range + 1f) / 2f * w
        drawRoundRect(track, cornerRadius = CornerRadius(h / 2, h / 2))
        if (seenMin != null && seenMax != null && seenMax > seenMin) {
            drawRect(seen, Offset(x(seenMin), 0f), Size(x(seenMax) - x(seenMin), h))
        }
        val a = x(minOf(0f, value))
        val b = x(maxOf(0f, value))
        drawRect(fill, Offset(a, h * 0.2f), Size(maxOf(b - a, 2f), h * 0.6f))
        for (m in marks) drawLine(tick, Offset(x(m), 0f), Offset(x(m), h), strokeWidth = 2f)
        drawLine(tick, Offset(w / 2, 0f), Offset(w / 2, h), strokeWidth = 3f)
    }
}

@Composable
private fun ExtensionCard(s: TesterState, modifier: Modifier) {
    Section("Extension", modifier) {
        val n = s.nunchuk
        if (n != null && n.size >= 7) {
            Label("Nunchuk stick ${n[0]}, ${n[1]}   accel ${n[2]} ${n[3]} ${n[4]}", mono = true)
            Label("C ${if (n[5] != 0) "●" else "○"}   Z ${if (n[6] != 0) "●" else "○"}", mono = true)
        } else {
            Label("Raw data: ${s.extRaw}", mono = true)
        }
    }
}

@Composable
private fun IrCard(s: TesterState, modifier: Modifier) {
    Section("IR camera: point at a sensor bar, candle or TV remote", modifier) {
        val dot = MaterialTheme.colorScheme.primary
        Canvas(
            Modifier.fillMaxWidth().aspectRatio(4f / 3f)
                .background(Color(0xFF101418), RoundedCornerShape(8.dp)),
        ) {
            for ((x, y) in s.ir) {
                // Mirror x so the dots move the way a pointer would.
                val px = (1f - x / 1023f) * size.width
                val py = y / 767f * size.height
                drawCircle(dot, radius = 10.dp.toPx(), center = Offset(px, py))
            }
        }
        Label(
            if (s.ir.isEmpty()) "No light sources seen"
            else s.ir.joinToString("  ") { "(${it.first}, ${it.second})" },
            mono = true,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ChecklistCard(s: TesterState, vm: TesterViewModel, modifier: Modifier) {
    val pass = LocalStatusColors.current.pass
    Section("Checklist", modifier) {
        for (c in s.checks) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (c.ok) "✓" else "○",
                    modifier = Modifier.width(28.dp),
                    color = if (c.ok) pass else MaterialTheme.colorScheme.outline,
                    fontWeight = FontWeight.Bold,
                    fontSize = 18.sp,
                )
                Label(c.label, color = if (c.ok) pass else Color.Unspecified)
            }
        }
        OutlinedButton(onClick = vm::clearChecks) { Text("Clear checklist") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ControlsCard(s: TesterState, vm: TesterViewModel, modifier: Modifier) {
    Section("Outputs and actions", modifier) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = s.rumble, onClick = vm::toggleRumble, label = { Text("Rumble") })
            for (i in 0..3) {
                FilterChip(selected = s.leds shr i and 1 != 0, onClick = { vm.toggleLed(i) }, label = { Text("LED ${i + 1}") })
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = vm::redetect) { Text("Re-detect") }
            OutlinedButton(onClick = vm::requestStatus) { Text("Battery") }
            Button(onClick = vm::disconnectRemote) { Text("Disconnect") }
        }
    }
}

@Composable
private fun DongleCard(s: TesterState, vm: TesterViewModel, modifier: Modifier) {
    Card(modifier) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Label("Connect to remotes automatically")
                if (s.local.isNotEmpty()) {
                    Label("Dongle ${s.local}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Switch(checked = s.scan, onCheckedChange = { vm.toggleScan() })
        }
    }
}

@Composable
private fun LogCard(s: TesterState, modifier: Modifier) {
    var open by rememberSaveable { mutableStateOf(false) }
    Card(modifier) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) {
            TextButton(onClick = { open = !open }) { Text(if (open) "Hide log" else "Show log (${s.logs.size})") }
            if (open) {
                for (line in s.logs.takeLast(40)) {
                    Text(line, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 13.sp)
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}
