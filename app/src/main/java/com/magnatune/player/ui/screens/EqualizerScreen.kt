package com.magnatune.player.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.magnatune.player.service.EqSpectrumFeed
import com.magnatune.player.service.EqSpectrumMeter
import com.magnatune.player.service.Equalizer
import com.magnatune.player.ui.theme.MagAccent
import com.magnatune.player.ui.theme.MagHairline
import com.magnatune.player.ui.theme.MagSecondary
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Settings → Equalizer: on/off, preset picker (My presets + built-ins), response curve, 10 vertical
 * band sliders, Reset / Save as… / Rename / Delete, Overall boost + Avoid distortion.
 * While music plays, a live spectrum (LED-style bars) is drawn behind the curve.
 * Spec shared with the web and iOS apps: navim4 docs/equalizer.md.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EqualizerScreen() {
    val s by Equalizer.state.collectAsStateWithLifecycle()
    val isUser = s.user.any { it.name == s.preset }
    var menuOpen by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf<String?>(null) }   // "save" / "rename" / null
    var nameText by remember { mutableStateOf("") }
    var nameError by remember { mutableStateOf("") }
    var confirmReplace by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    // live spectrum: the audio processor feeds samples only while this screen is open
    DisposableEffect(Unit) { EqSpectrumFeed.active = true; onDispose { EqSpectrumFeed.active = false } }
    val meter = remember { EqSpectrumMeter() }
    var frame by remember { mutableLongStateOf(0L) }
    var showBars by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        var last = 0L
        while (true) withFrameNanos { t ->
            if (t - last >= 33_000_000L) { last = t; showBars = meter.step(t); frame = t }
        }
    }

    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Equalizer", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground)
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Equalizer", color = MaterialTheme.colorScheme.onBackground)
                Text("Shape the sound: boost or cut bass, mids and treble.",
                    style = MaterialTheme.typography.bodySmall, color = MagSecondary)
            }
            Switch(checked = s.enabled, onCheckedChange = { Equalizer.setEnabled(it) })
        }
        HorizontalDivider(Modifier.padding(vertical = 12.dp))

        // Preset picker
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Preset", Modifier.weight(1f), color = MaterialTheme.colorScheme.onBackground)
            Box {
                TextButton(onClick = { menuOpen = true }) { Text("${s.preset}  ▾", color = MagAccent) }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    if (s.user.isNotEmpty()) {
                        DropdownMenuItem(text = { Text("My presets", color = MagSecondary, fontSize = 12.sp) }, onClick = {}, enabled = false)
                        s.user.forEach { p ->
                            DropdownMenuItem(text = { Text((if (p.name == s.preset) "✓ " else "    ") + p.name) },
                                onClick = { Equalizer.usePreset(p.name); menuOpen = false })
                        }
                    }
                    DropdownMenuItem(text = { Text("Presets", color = MagSecondary, fontSize = 12.sp) }, onClick = {}, enabled = false)
                    Equalizer.PRESETS.forEach { (name, _) ->
                        DropdownMenuItem(text = { Text((if (name == s.preset) "✓ " else "    ") + name) },
                            onClick = { Equalizer.usePreset(name); menuOpen = false })
                    }
                }
            }
        }

        EqCurve(s.gains, s.enabled, if (showBars) meter else null, frame, Modifier.fillMaxWidth().height(140.dp).padding(vertical = 6.dp))

        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            for (i in 0 until 10) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                    Text(dbText(s.gains[i]), fontSize = 11.sp, color = MagSecondary)
                    VerticalGainSlider(s.gains[i], { Equalizer.setGain(i, it) }, s.enabled,
                        Modifier.width(30.dp).height(160.dp).padding(vertical = 4.dp)
                            .semantics { contentDescription = "${freqText(Equalizer.BANDS[i])} hertz" })
                    Text(freqText(Equalizer.BANDS[i]), fontSize = 11.sp, color = MagSecondary)
                }
            }
        }
        Text("Drag a slider to boost or cut that band (dB). Double-tap a slider to reset it.",
            style = MaterialTheme.typography.bodySmall, color = MagSecondary, modifier = Modifier.padding(top = 6.dp))

        FlowRow(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { Equalizer.usePreset("Flat"); Equalizer.setBoost(0.0) }) { Text("Reset") }
            OutlinedButton(onClick = { nameText = if (isUser) s.preset else ""; nameError = ""; naming = "save" }) { Text("Save as…") }
            if (isUser) {
                OutlinedButton(onClick = { nameText = s.preset; nameError = ""; naming = "rename" }) { Text("Rename") }
                OutlinedButton(onClick = { confirmDelete = true }) { Text("Delete", color = Color(0xFFD9304A)) }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 12.dp))

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Overall boost", Modifier.weight(1f), color = MaterialTheme.colorScheme.onBackground)
            Text(dbText(s.boost) + " dB", color = MagAccent)
        }
        Slider(
            value = s.boost.toFloat(),
            onValueChange = { Equalizer.setBoost(it.toDouble()) },
            valueRange = Equalizer.BOOST_MIN.toFloat()..Equalizer.BOOST_MAX.toFloat(),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Overall boost" },
        )
        OutlinedButton(onClick = { Equalizer.avoidDistortion() }) { Text("Avoid distortion") }
        val m = Equalizer.maxBoost(s)
        Text(
            when {
                m == 0.0 -> "Turns the whole sound up or down. Your settings have no boosts, so they won't distort."
                s.boost <= -m -> "Your biggest boost is ${dbText(m)} dB and the overall level is ${dbText(s.boost)} dB, so boosted sounds won't distort."
                else -> "Your biggest boost is ${dbText(m)} dB, so loud music may distort. \u201cAvoid distortion\u201d sets this to ${dbText(-m)} dB."
            },
            style = MaterialTheme.typography.bodySmall, color = MagSecondary, modifier = Modifier.padding(top = 6.dp),
        )
    }

    naming?.let { mode ->
        AlertDialog(
            onDismissRequest = { naming = null },
            title = { Text(if (mode == "save") "Save preset" else "Rename preset") },
            text = {
                Column {
                    OutlinedTextField(nameText, { nameText = it; nameError = "" }, singleLine = true,
                        label = { Text("Name") })
                    if (nameError.isNotEmpty()) Text(nameError, color = Color(0xFFD9304A), fontSize = 12.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val err = if (mode == "save") Equalizer.saveAs(nameText) else Equalizer.rename(s.preset, nameText)
                    when (err) {
                        null -> naming = null
                        Equalizer.NameError.EXISTS -> if (mode == "save") { naming = null; confirmReplace = true } else nameError = "That name is already taken."
                        Equalizer.NameError.BUILTIN -> nameError = "That's a built-in preset name."
                        Equalizer.NameError.INVALID -> nameError = "Names are 1–40 characters."
                    }
                }) { Text(if (mode == "save") "Save" else "Rename") }
            },
            dismissButton = { TextButton(onClick = { naming = null }) { Text("Cancel") } },
        )
    }
    if (confirmReplace) {
        AlertDialog(
            onDismissRequest = { confirmReplace = false },
            title = { Text("Replace your preset “${nameText.trim()}”?") },
            confirmButton = { TextButton(onClick = { Equalizer.saveAs(nameText, overwrite = true); confirmReplace = false }) { Text("Replace") } },
            dismissButton = { TextButton(onClick = { confirmReplace = false }) { Text("Cancel") } },
        )
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete your preset “${s.preset}”?") },
            confirmButton = { TextButton(onClick = { Equalizer.delete(s.preset); confirmDelete = false }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

private fun dbText(g: Double): String {
    val t = if (g == Math.rint(g)) g.toInt().toString() else "%.1f".format(g)
    return if (g > 0) "+$t" else t
}
private fun freqText(f: Double) = if (f >= 1000) "${(f / 1000).toInt()}k" else "${f.toInt()}"

/** The combined response curve, 20 Hz–20 kHz (log), ±15 dB. */
@Composable
private fun EqCurve(gains: List<Double>, enabled: Boolean, meter: EqSpectrumMeter?, frame: Long, modifier: Modifier) {
    val grid = MagHairline
    val zero = MagSecondary
    val line = if (enabled) MagAccent else MagSecondary
    Canvas(modifier.clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))) {
        val w = size.width; val h = size.height
        fun x(f: Double) = (ln(f / 20) / ln(1000.0)).toFloat() * w
        fun y(db: Double) = ((15 - db.coerceIn(-15.0, 15.0)) / 30).toFloat() * h
        if (meter != null && frame >= 0) drawSpectrum(meter, w, h) { x(it) }
        for (d in listOf(12.0, 6.0, -6.0, -12.0)) drawLine(grid, Offset(0f, y(d)), Offset(w, y(d)), 1f)
        for (f in Equalizer.BANDS) drawLine(grid, Offset(x(f), 0f), Offset(x(f), h), 1f)
        drawLine(zero, Offset(0f, y(0.0)), Offset(w, y(0.0)), 1.5f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)))
        val p = Path()
        Equalizer.frequencyGrid(160).forEachIndexed { i, f ->
            val pt = Offset(x(f), y(if (enabled) Equalizer.responseDb(gains, f) else 0.0))
            if (i == 0) p.moveTo(pt.x, pt.y) else p.lineTo(pt.x, pt.y)
        }
        drawPath(p, line, style = Stroke(width = 2.5.dp.toPx(), join = StrokeJoin.Round, cap = StrokeCap.Round))
    }
}

/** A vertical −12…+12 dB slider in 0.5 dB steps. Drag on it; double-tap resets to 0. */
@Composable
private fun VerticalGainSlider(value: Double, onChange: (Double) -> Unit, enabled: Boolean, modifier: Modifier) {
    val cb by rememberUpdatedState(onChange)
    val accent = MagAccent
    val track = MagHairline
    val knobColor = MaterialTheme.colorScheme.surface
    val lo = Equalizer.MIN_DB; val hi = Equalizer.MAX_DB
    Canvas(
        modifier
            .pointerInput(Unit) {
                val knob = 22.dp.toPx()
                fun toDb(yPos: Float): Double {
                    val travel = (size.height - knob).coerceAtLeast(1f)
                    val f = (1 - (yPos - knob / 2) / travel).coerceIn(0f, 1f)
                    return lo + f * (hi - lo)
                }
                detectVerticalDragGestures(
                    onDragStart = { cb(toDb(it.y)) },
                    onVerticalDrag = { change, _ -> change.consume(); cb(toDb(change.position.y)) },
                )
            }
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { cb(0.0) }) },
    ) {
        val knob = 22.dp.toPx()
        val cx = size.width / 2
        val travel = size.height - knob
        val frac = ((value - lo) / (hi - lo)).toFloat()
        val ky = knob / 2 + (1 - frac) * travel
        drawLine(track, Offset(cx, knob / 2), Offset(cx, size.height - knob / 2), 4.dp.toPx(), StrokeCap.Round)
        drawLine(if (enabled) accent else track.copy(alpha = 1f), Offset(cx, size.height / 2), Offset(cx, ky), 4.dp.toPx(), StrokeCap.Round)
        drawCircle(Color.Black.copy(alpha = 0.18f), knob / 2 + 1.5f, Offset(cx, ky + 1.5f))
        drawCircle(knobColor, knob / 2, Offset(cx, ky))
        drawCircle(if (enabled) accent else track, knob / 2, Offset(cx, ky), style = Stroke(1.5.dp.toPx()))
    }
}

private val LedRed = Color(0xFFE5484D)
private val LedAmber = Color(0xFFF5A524)
private val LedGreen = Color(0xFF30A46C)

/** LED-style spectrum bars (31 third-octave bands on the curve's log axis), like the web/iOS apps. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSpectrum(m: EqSpectrumMeter, w: Float, h: Float, x: (Double) -> Float) {
    val seg = 18; val gap = 2.dp.toPx()
    val segH = (h - gap * (seg - 1)) / seg
    val b = EqSpectrumMeter.BANDS
    val colW = max(3f, (x(b[1]) - x(b[0])) * 0.72f)
    for (i in 0 until EqSpectrumMeter.BAND_COUNT) {
        val left = (x(b[i]) - colW / 2).coerceIn(0f, w - colW)
        val lit = Math.round(m.levels[i] * seg)
        val cap = min(seg - 1, Math.round(m.peaks[i] * seg) - 1)
        for (s in 0 until seg) {
            val on = s < lit; val isCap = s == cap && cap >= lit
            if (!on && !isCap) continue
            val c = if (s >= seg - 2) LedRed else if (s >= seg - 6) LedAmber else LedGreen
            drawRect(c.copy(alpha = if (on) 0.55f else 0.8f), Offset(left, h - (s + 1) * segH - s * gap), androidx.compose.ui.geometry.Size(colW, segH))
        }
    }
}
