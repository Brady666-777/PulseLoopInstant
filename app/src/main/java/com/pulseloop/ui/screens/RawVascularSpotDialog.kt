package com.pulseloop.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.pulseloop.R
import com.pulseloop.data.PulseLoopDatabase
import com.pulseloop.ring.PpgVascularDspEngine
import com.pulseloop.ring.PpgVascularDspEngine.ElasticityTier
import com.pulseloop.ring.PpgVascularDspEngine.VascularDspState
import com.pulseloop.ring.RawPpgMode
import com.pulseloop.ring.RawPpgStreamController
import com.pulseloop.ui.theme.PulseColors
import kotlinx.coroutines.delay
import java.util.Locale

private const val VASCULAR_SPOT_DURATION_SECONDS = 30

@Composable
fun RawVascularSpotDialog(
    rawPpgController: RawPpgStreamController,
    db: PulseLoopDatabase?,
    onDismiss: () -> Unit,
) {
    val liveState by rawPpgController.state.collectAsState()
    var measuring by remember { mutableStateOf(false) }
    var remainingSec by remember { mutableIntStateOf(VASCULAR_SPOT_DURATION_SECONDS) }
    var settledVascular by remember { mutableStateOf<VascularDspState?>(null) }
    var wearRejected by remember { mutableStateOf(false) }
    var sensorFault by remember { mutableStateOf(false) }

    // Load user height & age from Room profile for SI (height/ΔT) and vascular age reference.
    LaunchedEffect(db) {
        val profile = try { db?.userProfileDao()?.get() } catch (_: Exception) { null }
        val heightM = profile?.heightCm?.takeIf { it in 120.0..230.0 }?.div(100.0)
        val age = profile?.age?.takeIf { it in 18..90 }
        rawPpgController.configureVascularProfile(heightM, age)
    }

    // Countdown timer when measuring; guarantees flush + release (restoring 25 Hz) at end.
    LaunchedEffect(measuring) {
        if (!measuring) return@LaunchedEffect
        remainingSec = VASCULAR_SPOT_DURATION_SECONDS
        while (remainingSec > 0 && measuring) {
            delay(1000L)
            remainingSec--
        }
        if (measuring) {
            val finalState = rawPpgController.flush()
            settledVascular = finalState.vascular ?: settledVascular
            rawPpgController.release(RawPpgStreamController.TOKEN_SPOT_VASCULAR)
            measuring = false
        }
    }

    // Snapshot latest clean vascular result while streaming so late movement doesn't wipe it.
    LaunchedEffect(liveState.vascular) {
        val v = liveState.vascular
        if (measuring && v != null && v.cleanBeatCount >= PpgVascularDspEngine.MIN_BEATS_FOR_MORPHOLOGY) {
            settledVascular = v
        }
    }

    // Fast-fail if ring pushes 03 14 (AppECGPPGStatus: PPGStatus = not worn / sensor fault).
    LaunchedEffect(liveState.wearRejected, measuring) {
        if (measuring && liveState.wearRejected) {
            val finalState = rawPpgController.flush()
            settledVascular = finalState.vascular ?: settledVascular
            wearRejected = true
            sensorFault = liveState.sensorFault
            rawPpgController.release(RawPpgStreamController.TOKEN_SPOT_VASCULAR)
            measuring = false
        }
    }

    // Always release token & restore 25 Hz on dialog dismissal.
    DisposableEffect(Unit) {
        onDispose {
            rawPpgController.release(RawPpgStreamController.TOKEN_SPOT_VASCULAR)
        }
    }

    val display = if (measuring) (liveState.vascular ?: settledVascular) else settledVascular
    val waveform = if (measuring) liveState.recentWaveform else (display?.recentWaveform ?: emptyList())

    Dialog(
        onDismissRequest = {
            if (measuring) {
                rawPpgController.release(RawPpgStreamController.TOKEN_SPOT_VASCULAR)
                measuring = false
            }
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(PulseColors.card)
                .border(1.dp, PulseColors.borderStrong, RoundedCornerShape(24.dp))
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.raw_vascular_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = PulseColors.textPrimary,
                    )
                    Text(
                        text = stringResource(R.string.raw_vascular_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = PulseColors.textSecondary,
                    )
                }
                IconButton(
                    onClick = {
                        if (measuring) {
                            rawPpgController.release(RawPpgStreamController.TOKEN_SPOT_VASCULAR)
                            measuring = false
                        }
                        onDismiss()
                    },
                ) {
                    Icon(Icons.Default.Close, contentDescription = null, tint = PulseColors.textSecondary)
                }
            }

            // Live 100 Hz Scrolling PPG Strip
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(74.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(PulseColors.secondaryBackground)
                    .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(14.dp))
                    .padding(8.dp),
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    if (waveform.size >= 4) {
                        val minV = waveform.min()
                        val maxV = waveform.max()
                        val span = (maxV - minV).coerceAtLeast(1e-3f)
                        val path = Path()
                        val stepX = size.width / (waveform.size - 1)
                        waveform.forEachIndexed { idx, v ->
                            val x = idx * stepX
                            val y = size.height - ((v - minV) / span) * (size.height * 0.84f) - size.height * 0.08f
                            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        drawPath(
                            path = path,
                            color = if (liveState.isArtifact) PulseColors.warning else PulseColors.success,
                            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                    }
                }
                if (measuring) {
                    val rateHz = (liveState.vascular?.effectiveSampleRateHz ?: PpgVascularDspEngine.DEFAULT_SAMPLE_RATE_HZ).toInt()
                    val sqiText = liveState.sqi?.let {
                        String.format(Locale.US, "%d Hz · SQI %.2f", rateHz, it)
                    } ?: String.format(Locale.US, "%d Hz · %d pts", rateHz, liveState.sampleCount)
                    Text(
                        text = sqiText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (liveState.isArtifact) PulseColors.warning else PulseColors.textSecondary,
                        modifier = Modifier.align(Alignment.TopEnd),
                    )
                }
            }

            // Ensemble Pulse Contour Card (with Systolic Peak / Notch / Reflected Wave markers)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(PulseColors.secondaryBackground)
                    .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(14.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val beats = display?.cleanBeatCount ?: 0
                Text(
                    text = if (beats >= PpgVascularDspEngine.MIN_BEATS_FOR_MORPHOLOGY) {
                        stringResource(R.string.raw_vascular_contour_title, beats)
                    } else {
                        stringResource(R.string.raw_vascular_contour_waiting)
                    },
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = PulseColors.textSecondary,
                )
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(92.dp),
                ) {
                    val tpl = display?.ensembleTemplate.orEmpty()
                    if (tpl.size >= 10) {
                        val path = Path()
                        val stepX = size.width / (tpl.size - 1)
                        val padY = 10.dp.toPx()
                        val h = size.height - padY * 2
                        tpl.forEachIndexed { i, v ->
                            val x = i * stepX
                            val y = padY + (1f - v.coerceIn(0f, 1f)) * h
                            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                        }
                        drawPath(
                            path = path,
                            color = PulseColors.info,
                            style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                        )
                        fun marker(idx: Int?, color: Color) {
                            if (idx != null && idx in tpl.indices) {
                                val x = idx * stepX
                                val y = padY + (1f - tpl[idx].coerceIn(0f, 1f)) * h
                                drawCircle(color = color, radius = 4.5.dp.toPx(), center = Offset(x, y))
                            }
                        }
                        marker(display?.systolicPeakIndex, PulseColors.heartRate)
                        marker(display?.dicroticNotchIndex, PulseColors.warning)
                        marker(display?.diastolicPeakIndex, PulseColors.success)
                    }
                }
            }

            // Vascular Age / Elasticity Trend Summary Banner
            if (display?.elasticityTier != null) {
                val tierColor = when (display.elasticityTier) {
                    ElasticityTier.ELASTIC -> PulseColors.success
                    ElasticityTier.NORMAL -> PulseColors.info
                    ElasticityTier.STIFF_TREND -> PulseColors.warning
                }
                val tierText = when (display.elasticityTier) {
                    ElasticityTier.ELASTIC -> stringResource(R.string.raw_vascular_tier_elastic)
                    ElasticityTier.NORMAL -> stringResource(R.string.raw_vascular_tier_normal)
                    ElasticityTier.STIFF_TREND -> stringResource(R.string.raw_vascular_tier_stiff)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(tierColor.copy(alpha = 0.12f))
                        .border(1.dp, tierColor.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.raw_vascular_age_title),
                            fontSize = 11.sp,
                            color = PulseColors.textSecondary,
                        )
                        Text(
                            text = if (display.estimatedVascularAge != null && display.vascularAgeDeltaYears != null) {
                                stringResource(
                                    R.string.raw_vascular_age_value,
                                    display.estimatedVascularAge,
                                    display.vascularAgeDeltaYears,
                                )
                            } else {
                                tierText
                            },
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = PulseColors.textPrimary,
                        )
                    }
                    Text(
                        text = tierText,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = tierColor,
                    )
                }
            }

            // 2x2 Morphology Metrics Grid: SI / RI / ΔT / APG b/a
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VascularMetricCell(
                    label = stringResource(R.string.raw_vascular_metric_si),
                    value = display?.stiffnessIndexMps?.let { String.format(Locale.US, "%.2f", it) } ?: "--",
                    unit = "m/s",
                    accent = PulseColors.info,
                    modifier = Modifier.weight(1f),
                )
                VascularMetricCell(
                    label = stringResource(R.string.raw_vascular_metric_ri),
                    value = display?.reflectionIndexPercent?.let { String.format(Locale.US, "%.0f", it) } ?: "--",
                    unit = "%",
                    accent = PulseColors.success,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VascularMetricCell(
                    label = stringResource(R.string.raw_vascular_metric_dt),
                    value = display?.deltaTMs?.let { String.format(Locale.US, "%.0f", it) } ?: "--",
                    unit = "ms",
                    accent = PulseColors.accent,
                    modifier = Modifier.weight(1f),
                )
                VascularMetricCell(
                    label = stringResource(R.string.raw_vascular_metric_ba),
                    value = display?.apgBOverA?.let { String.format(Locale.US, "%.2f", it) } ?: "--",
                    unit = "",
                    accent = PulseColors.hrv,
                    modifier = Modifier.weight(1f),
                )
            }

            if (display?.usesReferenceHeight == true) {
                Text(
                    text = stringResource(R.string.raw_vascular_ref_height_note),
                    fontSize = 11.sp,
                    color = PulseColors.textMuted,
                )
            }

            // Progress bar & Start/Stop button
            if (measuring) {
                LinearProgressIndicator(
                    progress = {
                        ((VASCULAR_SPOT_DURATION_SECONDS - remainingSec).toFloat() / VASCULAR_SPOT_DURATION_SECONDS)
                            .coerceIn(0f, 1f)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    color = PulseColors.info,
                )
                OutlinedButton(
                    onClick = {
                        val finalState = rawPpgController.flush()
                        settledVascular = finalState.vascular ?: settledVascular
                        rawPpgController.release(RawPpgStreamController.TOKEN_SPOT_VASCULAR)
                        measuring = false
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Text("${stringResource(R.string.raw_vascular_stop)} (${remainingSec}s)")
                }
            } else {
                if (wearRejected) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(PulseColors.warning.copy(alpha = 0.12f))
                            .border(1.dp, PulseColors.warning.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = stringResource(
                                if (sensorFault) R.string.raw_ppg_summary_sensor_fault
                                else R.string.raw_ppg_summary_not_worn
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = PulseColors.textPrimary,
                        )
                    }
                }
                Button(
                    onClick = {
                        settledVascular = null
                        wearRejected = false
                        sensorFault = false
                        if (rawPpgController.acquire(RawPpgStreamController.TOKEN_SPOT_VASCULAR, RawPpgMode.GREEN_IR_100HZ)) {
                            measuring = true
                        }
                    },
                    enabled = rawPpgController.isSupportedAndConnected,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Text(stringResource(R.string.raw_vascular_start))
                }
            }

            Text(
                text = stringResource(R.string.raw_vascular_disclaimer),
                fontSize = 11.sp,
                color = PulseColors.textMuted,
            )
        }
    }
}

@Composable
private fun VascularMetricCell(
    label: String,
    value: String,
    unit: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(PulseColors.cardSoft)
            .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(label, fontSize = 11.sp, color = PulseColors.textSecondary)
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(value, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = accent)
            if (unit.isNotEmpty()) {
                Text(unit, fontSize = 11.sp, color = PulseColors.textMuted, modifier = Modifier.padding(bottom = 2.dp))
            }
        }
    }
}
