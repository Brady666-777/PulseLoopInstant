package com.pulseloop.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.pulseloop.R
import com.pulseloop.service.CycleTrackerEngine.CyclePhase
import com.pulseloop.service.CycleTrackerEngine.CycleStatus
import com.pulseloop.settings.CyclePrefsStore
import com.pulseloop.ui.theme.PulseColors
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private val shortDateFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd")

@Composable
fun CycleTrackerCard(
    status: CycleStatus?,
    onTapManage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(20.dp)
    val accent = when (status?.phase) {
        CyclePhase.MENSTRUAL -> PulseColors.heartRate
        CyclePhase.FOLLICULAR -> PulseColors.info
        CyclePhase.FERTILE_WINDOW -> PulseColors.success
        CyclePhase.OVULATION -> PulseColors.readiness
        CyclePhase.LUTEAL -> PulseColors.temperature
        null -> PulseColors.bloodPressure
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(PulseColors.card)
            .border(1.dp, PulseColors.borderSubtle, shape)
            .clickable { onTapManage() }
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (status != null) {
                    stringResource(R.string.cycle_day_label, status.cycleDay)
                } else {
                    stringResource(R.string.cycle_title)
                },
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = PulseColors.textPrimary,
            )
            if (status != null) {
                Text(
                    text = phaseLabel(status.phase),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(accent.copy(alpha = 0.14f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }

        if (status == null) {
            Text(
                text = stringResource(R.string.cycle_no_period_logged),
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = PulseColors.textSecondary,
            )
        } else {
            val nextDateText = LocalDate.ofEpochDay(status.predictedNextPeriodEpochDay).format(shortDateFmt)
            val fertileStartText = LocalDate.ofEpochDay(status.fertileWindowStartEpochDay).format(shortDateFmt)
            val fertileEndText = LocalDate.ofEpochDay(status.fertileWindowEndEpochDay).format(shortDateFmt)

            Text(
                text = if (status.daysUntilNextPeriod > 0) {
                    stringResource(R.string.cycle_next_period, nextDateText, status.daysUntilNextPeriod)
                } else {
                    stringResource(R.string.cycle_next_period_due, nextDateText)
                },
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = PulseColors.textPrimary,
            )
            Text(
                text = stringResource(R.string.cycle_fertile_range, fertileStartText, fertileEndText),
                fontSize = 12.sp,
                color = PulseColors.textSecondary,
            )
            val bbtText = status.bbtShift?.let { shift ->
                stringResource(R.string.cycle_bbt_confirmed, shift.avgRiseC)
            } ?: stringResource(R.string.cycle_bbt_watching)
            Text(
                text = bbtText,
                fontSize = 11.sp,
                fontWeight = if (status.ovulationConfirmedByBbt) FontWeight.SemiBold else FontWeight.Normal,
                color = if (status.ovulationConfirmedByBbt) PulseColors.temperature else PulseColors.textMuted,
            )
        }
    }
}

@Composable
fun CycleTrackerDialog(
    store: CyclePrefsStore,
    onDismiss: () -> Unit,
) {
    val prefs by store.state.collectAsState()
    val todayEpoch = remember { LocalDate.now().toEpochDay() }
    var cycleLenSlider by remember(prefs.defaultCycleLengthDays) {
        mutableFloatStateOf(prefs.defaultCycleLengthDays.toFloat())
    }

    Dialog(
        onDismissRequest = onDismiss,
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.cycle_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = PulseColors.textPrimary,
                )
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = null, tint = PulseColors.textSecondary)
                }
            }

            // Enable/Disable opt-in switch
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(PulseColors.cardSoft)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.cycle_enable_toggle),
                    fontSize = 13.sp,
                    color = PulseColors.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = prefs.enabled,
                    onCheckedChange = { store.setEnabled(it) },
                )
            }

            // Quick log period start buttons (Today / 3d ago / 7d ago / 14d ago)
            Button(
                onClick = { store.logPeriodStart(todayEpoch) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text(stringResource(R.string.cycle_log_today))
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(3, 7, 14).forEach { daysAgo ->
                    OutlinedButton(
                        onClick = { store.logPeriodStart(todayEpoch - daysAgo) },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.cycle_log_days_ago, daysAgo),
                            fontSize = 12.sp,
                            maxLines = 1,
                        )
                    }
                }
            }

            // Typical cycle length slider
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.cycle_length_label, cycleLenSlider.roundToInt()),
                    fontSize = 12.sp,
                    color = PulseColors.textSecondary,
                )
                Slider(
                    value = cycleLenSlider,
                    onValueChange = { cycleLenSlider = it },
                    onValueChangeFinished = {
                        store.setDefaults(cycleLenSlider.roundToInt(), prefs.periodLengthDays)
                    },
                    valueRange = 21f..40f,
                    steps = 18,
                )
            }

            // Logged period starts list
            if (prefs.periodStartEpochDays.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.cycle_logged_starts),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = PulseColors.textSecondary,
                )
                prefs.periodStartEpochDays.reversed().take(6).forEach { epochDay ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(PulseColors.secondaryBackground)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = LocalDate.ofEpochDay(epochDay).toString(),
                            fontSize = 13.sp,
                            color = PulseColors.textPrimary,
                        )
                        IconButton(
                            onClick = { store.removePeriodStart(epochDay) },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = null,
                                tint = PulseColors.textMuted,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            Text(
                text = stringResource(R.string.cycle_disclaimer),
                fontSize = 11.sp,
                lineHeight = 15.sp,
                color = PulseColors.textMuted,
            )
        }
    }
}

@Composable
private fun phaseLabel(phase: CyclePhase): String = when (phase) {
    CyclePhase.MENSTRUAL -> stringResource(R.string.cycle_phase_menstrual)
    CyclePhase.FOLLICULAR -> stringResource(R.string.cycle_phase_follicular)
    CyclePhase.FERTILE_WINDOW -> stringResource(R.string.cycle_phase_fertile)
    CyclePhase.OVULATION -> stringResource(R.string.cycle_phase_ovulation)
    CyclePhase.LUTEAL -> stringResource(R.string.cycle_phase_luteal)
}
