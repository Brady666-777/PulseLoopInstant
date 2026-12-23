package com.pulseloop.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pulseloop.R
import com.pulseloop.service.ReadinessAndRadarEngine
import com.pulseloop.service.ReadinessAndRadarEngine.ContributorKind
import com.pulseloop.service.ReadinessAndRadarEngine.ContributorStatus
import com.pulseloop.service.ReadinessAndRadarEngine.RadarLevel
import com.pulseloop.service.ReadinessAndRadarEngine.RadarSignal
import com.pulseloop.service.ReadinessAndRadarEngine.RadarSignalKind
import com.pulseloop.service.ReadinessAndRadarEngine.ReadinessContributor
import com.pulseloop.service.ReadinessAndRadarEngine.ReadinessResult
import com.pulseloop.service.ReadinessAndRadarEngine.ReadinessTier
import com.pulseloop.service.ReadinessAndRadarEngine.SkinTempBaseline
import com.pulseloop.service.ReadinessAndRadarEngine.SymptomRadarResult
import com.pulseloop.ui.theme.PulseColors
import java.util.Locale
import kotlin.math.abs

/**
 * Compact Oura-inspired Readiness + Skin Temp Δ°C + Symptom Radar card on the Today dashboard.
 * Stays single-row compact when collapsed and expands on tap to reveal contributor bars and the
 * 14-day Skin Temp Δ°C deviation sparkline. Automatically expands the Symptom Radar banner when
 * minor or major physiological strain signs are detected against personal baselines.
 */
@Composable
fun ReadinessRadarCard(
    readiness: ReadinessResult?,
    tempBaseline: SkinTempBaseline?,
    symptomRadar: SymptomRadarResult?,
    modifier: Modifier = Modifier,
) {
    // Only render once at least one signal (Readiness, Skin Temp, or Radar baseline) exists.
    if (readiness == null && tempBaseline == null && (symptomRadar == null || !symptomRadar.hasBaseline)) {
        return
    }

    var expanded by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(22.dp)

    val scoreColor = when (readiness?.tier) {
        ReadinessTier.OPTIMAL -> PulseColors.readiness
        ReadinessTier.GOOD -> PulseColors.success
        ReadinessTier.FAIR -> PulseColors.warning
        ReadinessTier.PAY_ATTENTION -> PulseColors.danger
        null -> PulseColors.textMuted
    }
    val tierLabel = when (readiness?.tier) {
        ReadinessTier.OPTIMAL -> stringResource(R.string.readiness_tier_optimal)
        ReadinessTier.GOOD -> stringResource(R.string.readiness_tier_good)
        ReadinessTier.FAIR -> stringResource(R.string.readiness_tier_fair)
        ReadinessTier.PAY_ATTENTION -> stringResource(R.string.readiness_tier_attention)
        null -> stringResource(R.string.readiness_calibrating)
    }

    val radarLevel = symptomRadar?.level ?: RadarLevel.NO_SIGNS
    val radarAccent = when (radarLevel) {
        RadarLevel.MAJOR_SIGNS -> PulseColors.danger
        RadarLevel.MINOR_SIGNS -> PulseColors.warning
        RadarLevel.NO_SIGNS -> if (symptomRadar?.hasBaseline == true) PulseColors.success else PulseColors.textMuted
    }
    val radarLabel = when {
        radarLevel == RadarLevel.MAJOR_SIGNS -> stringResource(R.string.radar_major_signs)
        radarLevel == RadarLevel.MINOR_SIGNS -> stringResource(R.string.radar_minor_signs)
        symptomRadar?.hasBaseline == true -> stringResource(R.string.radar_no_signs)
        else -> stringResource(R.string.radar_calibrating)
    }

    val borderTint = when (radarLevel) {
        RadarLevel.MAJOR_SIGNS -> PulseColors.danger.copy(alpha = 0.45f)
        RadarLevel.MINOR_SIGNS -> PulseColors.warning.copy(alpha = 0.35f)
        RadarLevel.NO_SIGNS -> PulseColors.borderSubtle
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                Brush.linearGradient(
                    listOf(
                        PulseColors.card,
                        PulseColors.cardSoft.copy(alpha = 0.92f),
                    ),
                ),
            )
            .border(1.dp, borderTint, shape)
            .clickable { expanded = !expanded }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // ── Header Row ─────────────────────────────────────────────────────
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ReadinessScoreRing(
                score = readiness?.score,
                color = scoreColor,
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.readiness_title),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = PulseColors.textPrimary,
                    )
                    Text(
                        text = tierLabel,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = scoreColor,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(scoreColor.copy(alpha = 0.14f))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }

                // Symptom Radar one-line status
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(radarAccent),
                    )
                    Text(
                        text = radarLabel,
                        fontSize = 12.sp,
                        color = if (radarLevel == RadarLevel.NO_SIGNS) PulseColors.textSecondary else radarAccent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Right side: Skin Temp Δ°C pill + expand chevron
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                tempBaseline?.let { tb ->
                    SkinTempDeltaPill(tb)
                }
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    tint = PulseColors.textMuted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // ── Symptom Radar Alert Banner (auto-shown on MINOR / MAJOR signs) ──
        if (symptomRadar != null && symptomRadar.level != RadarLevel.NO_SIGNS) {
            SymptomRadarAlertBanner(symptomRadar)
        }

        // ── Expandable Breakdown: Contributors + 14d Skin Temp Δ°C chart ───
        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (readiness != null && readiness.contributors.isNotEmpty()) {
                    readiness.contributors.forEach { contributor ->
                        ContributorRow(contributor)
                    }
                }

                if (tempBaseline != null && tempBaseline.hasBaseline && tempBaseline.trendPoints.size >= 2) {
                    SkinTempDeltaChart(tempBaseline)
                }

                Text(
                    text = stringResource(R.string.radar_disclaimer),
                    fontSize = 11.sp,
                    color = PulseColors.textMuted,
                )
            }
        }
    }
}

@Composable
private fun ReadinessScoreRing(score: Int?, color: Color) {
    Box(
        modifier = Modifier.size(54.dp),
        contentAlignment = Alignment.Center,
    ) {
        val sweep = ((score ?: 0).coerceIn(0, 100) / 100f) * 360f
        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokePx = 5.dp.toPx()
            val inset = strokePx / 2f
            val arcSize = Size(size.width - strokePx, size.height - strokePx)
            drawArc(
                color = PulseColors.elevated,
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
            if (score != null) {
                drawArc(
                    color = color,
                    startAngle = -90f,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
            }
        }
        Text(
            text = score?.toString() ?: "—",
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold,
            color = if (score != null) PulseColors.textPrimary else PulseColors.textMuted,
        )
    }
}

@Composable
private fun SkinTempDeltaPill(tb: SkinTempBaseline) {
    val delta = tb.deltaC
    val tint = when {
        delta == null -> PulseColors.temperature
        delta >= 0.7 -> PulseColors.danger
        delta >= 0.4 -> PulseColors.warning
        abs(delta) <= 0.2 -> PulseColors.temperature
        else -> PulseColors.info
    }
    val text = if (delta != null) {
        String.format(Locale.US, "%+.1f°C", delta)
    } else {
        stringResource(
            R.string.readiness_temp_baseline_calibrating,
            tb.daysInBaseline.coerceAtMost(ReadinessAndRadarEngine.MIN_BASELINE_DAYS),
            ReadinessAndRadarEngine.MIN_BASELINE_DAYS,
        )
    }

    Column(horizontalAlignment = Alignment.End) {
        Text(
            text = stringResource(R.string.readiness_temp_delta_label),
            fontSize = 10.sp,
            color = PulseColors.textMuted,
        )
        Text(
            text = text,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = tint,
        )
    }
}

@Composable
private fun SymptomRadarAlertBanner(radar: SymptomRadarResult) {
    val isMajor = radar.level == RadarLevel.MAJOR_SIGNS
    val accent = if (isMajor) PulseColors.danger else PulseColors.warning
    val body = stringResource(
        if (isMajor) R.string.radar_banner_major_body else R.string.radar_banner_minor_body,
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(accent.copy(alpha = 0.12f))
            .border(1.dp, accent.copy(alpha = 0.30f), RoundedCornerShape(14.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = body,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = PulseColors.textPrimary,
        )
        if (radar.signals.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                radar.signals.take(3).forEach { sig ->
                    val chipText = formatRadarSignal(sig)
                    Text(
                        text = chipText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(accent.copy(alpha = 0.16f))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun formatRadarSignal(sig: RadarSignal): String = when (sig.kind) {
    RadarSignalKind.ELEVATED_TEMPERATURE -> stringResource(R.string.radar_sig_temp, sig.deltaValue)
    RadarSignalKind.ELEVATED_RHR -> stringResource(R.string.radar_sig_rhr, sig.deltaValue)
    RadarSignalKind.SUPPRESSED_HRV -> stringResource(R.string.radar_sig_hrv, sig.deltaValue)
    RadarSignalKind.ELEVATED_RESPIRATORY_RATE -> stringResource(R.string.radar_sig_resp, sig.deltaValue)
}

@Composable
private fun ContributorRow(c: ReadinessContributor) {
    val label = when (c.kind) {
        ContributorKind.RESTING_HR -> stringResource(R.string.readiness_contrib_rhr)
        ContributorKind.HRV -> stringResource(R.string.readiness_contrib_hrv)
        ContributorKind.SKIN_TEMP -> stringResource(R.string.readiness_contrib_temp)
        ContributorKind.SLEEP -> stringResource(R.string.readiness_contrib_sleep)
        ContributorKind.ACTIVITY_BALANCE -> stringResource(R.string.readiness_contrib_activity)
    }
    val barColor = when (c.status) {
        ContributorStatus.OPTIMAL -> PulseColors.success
        ContributorStatus.GOOD -> PulseColors.info
        ContributorStatus.ATTENTION -> PulseColors.warning
    }
    val detail = when (c.kind) {
        ContributorKind.RESTING_HR -> {
            val base = c.deltaValue?.let { String.format(Locale.US, " (%+.0f)", it) } ?: ""
            String.format(Locale.US, "%.0f bpm%s", c.currentValue, base)
        }
        ContributorKind.HRV -> {
            val base = c.deltaValue?.let { String.format(Locale.US, " (%+.0f)", it) } ?: ""
            String.format(Locale.US, "%.0f ms%s", c.currentValue, base)
        }
        ContributorKind.SKIN_TEMP -> {
            String.format(Locale.US, "%+.1f°C", c.deltaValue ?: 0.0)
        }
        ContributorKind.SLEEP -> {
            val mins = c.currentValue.toInt()
            if (c.baselineValue != null) "${mins / 60}h ${mins % 60}m" else "${c.score}/100"
        }
        ContributorKind.ACTIVITY_BALANCE -> {
            String.format(Locale.US, "%,d", c.currentValue.toInt())
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, fontSize = 12.sp, color = PulseColors.textSecondary)
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(detail, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = PulseColors.textPrimary)
                Text(
                    "${c.score}",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = barColor,
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(5.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(PulseColors.elevated),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth((c.score / 100f).coerceIn(0.05f, 1f))
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(3.dp))
                    .background(barColor),
            )
        }
    }
}

@Composable
private fun SkinTempDeltaChart(tb: SkinTempBaseline) {
    val baseline = tb.baselineC ?: return
    val points = tb.trendPoints
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(PulseColors.secondaryBackground)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(R.string.readiness_temp_trend_title, baseline),
            fontSize = 11.sp,
            color = PulseColors.textSecondary,
        )
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
        ) {
            val midY = size.height / 2f
            // Zero-baseline reference line
            drawLine(
                color = PulseColors.borderStrong,
                start = Offset(0f, midY),
                end = Offset(size.width, midY),
                strokeWidth = 1.dp.toPx(),
            )
            val count = points.size.coerceAtLeast(1)
            val slotW = size.width / count
            val barW = (slotW * 0.52f).coerceIn(4.dp.toPx(), 14.dp.toPx())
            val maxRangeC = 1.2f

            points.forEachIndexed { i, pt ->
                val d = (pt.deltaC ?: 0.0).toFloat().coerceIn(-maxRangeC, maxRangeC)
                val barH = (abs(d) / maxRangeC) * (midY - 3.dp.toPx())
                val minVisibleH = 2.dp.toPx()
                val h = barH.coerceAtLeast(minVisibleH)
                val x = i * slotW + (slotW - barW) / 2f
                val top = if (d >= 0f) midY - h else midY
                val barColor = when {
                    d >= 0.7f -> PulseColors.danger
                    d >= 0.4f -> PulseColors.warning
                    d >= 0f -> PulseColors.temperature
                    else -> PulseColors.info
                }
                drawRoundRect(
                    color = barColor,
                    topLeft = Offset(x, top),
                    size = Size(barW, h),
                    cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
                )
            }
        }
    }
}
