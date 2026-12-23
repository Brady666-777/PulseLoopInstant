package com.pulseloop.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.pulseloop.R
import com.pulseloop.data.PulseLoopDatabase
import com.pulseloop.mqtt.MqttLivePublisher
import com.pulseloop.ring.MeasurementKind
import com.pulseloop.ring.PpgDspEngine
import com.pulseloop.ring.RawPpgMode
import com.pulseloop.ring.RawPpgSpotSettler
import com.pulseloop.ring.RawPpgSpotSnapshot
import com.pulseloop.ring.RawPpgStreamController
import com.pulseloop.ui.theme.PulseColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs

private enum class RawPpgSpotPhase {
    IDLE,
    MEASURING,
    FINISHED,
}

@Composable
fun RawPpgSpotDialog(
    rawPpgController: RawPpgStreamController,
    db: PulseLoopDatabase?,
    onSaved: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val rawPpgState by rawPpgController.state.collectAsState()

    var phase by remember { mutableStateOf(RawPpgSpotPhase.IDLE) }
    var selectedDurationSeconds by remember { mutableIntStateOf(RawPpgSpotSettler.SPOT_DURATION_SECONDS) }
    var selectedSampleRateHz by remember { mutableIntStateOf(100) }
    var remainingSeconds by remember { mutableIntStateOf(RawPpgSpotSettler.SPOT_DURATION_SECONDS) }
    var settledResult by remember { mutableStateOf<RawPpgSpotSnapshot?>(null) }
    var savedToRoom by remember { mutableStateOf(false) }
    var savedWithHrv by remember { mutableStateOf(false) }
    var frozenWaveform by remember { mutableStateOf<List<Float>>(emptyList()) }
    var frozenTotalBeats by remember { mutableIntStateOf(0) }
    var frozenCleanCoverage by remember { mutableStateOf<Double?>(null) }
    var startFailed by remember { mutableStateOf(false) }
    var disconnectedDuringRun by remember { mutableStateOf(false) }
    var wearRejectedDuringRun by remember { mutableStateOf(false) }
    var sensorFaultDuringRun by remember { mutableStateOf(false) }
    var completedOnce by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(false) }
    var settler by remember { mutableStateOf(RawPpgSpotSettler()) }

    fun startMeasurement() {
        rawPpgController.release(RawPpgStreamController.TOKEN_SPOT_MEASURE)
        settler = RawPpgSpotSettler()
        remainingSeconds = selectedDurationSeconds
        settledResult = null
        savedToRoom = false
        savedWithHrv = false
        frozenWaveform = emptyList()
        frozenTotalBeats = 0
        frozenCleanCoverage = null
        startFailed = false
        disconnectedDuringRun = false
        wearRejectedDuringRun = false
        sensorFaultDuringRun = false
        completedOnce = false
        val acquired = rawPpgController.acquire(
            token = RawPpgStreamController.TOKEN_SPOT_MEASURE,
            mode = RawPpgMode.GREEN_IR,
            requestedSampleRateHz = selectedSampleRateHz,
        )
        if (!acquired) {
            startFailed = true
            phase = RawPpgSpotPhase.FINISHED
        } else {
            phase = RawPpgSpotPhase.MEASURING
        }
    }

    fun finishAndPersist(
        disconnected: Boolean = false,
        wearRejected: Boolean = false,
        sensorFault: Boolean = false,
    ) {
        if (completedOnce) return
        completedOnce = true
        val preReleaseState = rawPpgController.flush()
        if (preReleaseState.recentWaveform.isNotEmpty()) {
            frozenWaveform = preReleaseState.recentWaveform.toList()
        }
        val settled = settler.settle(preReleaseState)
        frozenTotalBeats = maxOf(preReleaseState.totalBeats, frozenTotalBeats, settled?.totalBeats ?: 0)
        frozenCleanCoverage = settled?.cleanWindowCoverage ?: preReleaseState.cleanWindowCoverage ?: frozenCleanCoverage
        settledResult = settled
        disconnectedDuringRun = disconnected
        wearRejectedDuringRun = wearRejected
        sensorFaultDuringRun = sensorFault
        rawPpgController.release(RawPpgStreamController.TOKEN_SPOT_MEASURE)
        phase = RawPpgSpotPhase.FINISHED
        if (settled != null && db != null) {
            scope.launch {
                val entities = RawPpgSpotSettler.buildMeasurementEntities(settled)
                val hasHrv = entities.any { it.kindRaw == MeasurementKind.HRV.name }
                withContext(Dispatchers.IO) {
                    for (entity in entities) {
                        db.measurementDao().insert(entity)
                    }
                }
                savedWithHrv = hasHrv
                savedToRoom = true
                MqttLivePublisher.publishLive(context)
                onSaved()
            }
        }
    }

    DisposableEffect(rawPpgController) {
        onDispose {
            rawPpgController.release(RawPpgStreamController.TOKEN_SPOT_MEASURE)
        }
    }

    LaunchedEffect(rawPpgState, phase, startFailed) {
        if (phase != RawPpgSpotPhase.MEASURING || startFailed) return@LaunchedEffect
        if (rawPpgState.recentWaveform.isNotEmpty()) {
            frozenWaveform = rawPpgState.recentWaveform.toList()
        }
        if (rawPpgState.totalBeats > frozenTotalBeats) {
            frozenTotalBeats = rawPpgState.totalBeats
        }
        if (rawPpgState.cleanWindowCoverage != null) {
            frozenCleanCoverage = rawPpgState.cleanWindowCoverage
        }
        settler.record(rawPpgState)
        if (rawPpgState.isStreaming && rawPpgState.sampleCount > 0L) {
            MqttLivePublisher.onRawPpgUpdated(context, rawPpgState)
        }
        if (rawPpgState.wearRejected) {
            finishAndPersist(wearRejected = true, sensorFault = rawPpgState.sensorFault)
            return@LaunchedEffect
        }
        if (!rawPpgState.isConnected || !rawPpgState.isSupported) {
            finishAndPersist(disconnected = true)
        }
    }

    LaunchedEffect(phase, startFailed) {
        if (phase != RawPpgSpotPhase.MEASURING || startFailed) return@LaunchedEffect
        while (remainingSeconds > 0 && phase == RawPpgSpotPhase.MEASURING) {
            delay(1000L)
            remainingSeconds = (remainingSeconds - 1).coerceAtLeast(0)
        }
        if (remainingSeconds == 0 && phase == RawPpgSpotPhase.MEASURING) {
            finishAndPersist()
        }
    }

    val canSelectConfig = phase != RawPpgSpotPhase.MEASURING
    val canSelectDuration = canSelectConfig || (!startFailed && !rawPpgState.isLocked)
    val isArtifact = rawPpgState.isArtifact ||
        (rawPpgState.sqi != null && rawPpgState.sqi!! < PpgDspEngine.DEFAULT_SQI_THRESHOLD)

    val displayHr = if (phase == RawPpgSpotPhase.MEASURING) {
        rawPpgState.latestHrBpm ?: rawPpgState.meanHrBpm
    } else {
        settledResult?.hrBpm
    }
    val displayRmssd = if (phase == RawPpgSpotPhase.MEASURING) {
        rawPpgState.rmssdMs
    } else {
        settledResult?.rmssdMs
    }
    val displaySdnn = if (phase == RawPpgSpotPhase.MEASURING) {
        rawPpgState.sdnnMs
    } else {
        settledResult?.sdnnMs
    }
    val displayPnn50 = if (phase == RawPpgSpotPhase.MEASURING) {
        rawPpgState.pnn50Percent
    } else {
        settledResult?.pnn50Percent
    }
    val displayMeanIbi = if (phase == RawPpgSpotPhase.MEASURING) {
        rawPpgState.meanIbiMs
    } else {
        settledResult?.meanIbiMs
    }
    val displayCleanCoverage = if (phase == RawPpgSpotPhase.MEASURING) {
        rawPpgState.cleanWindowCoverage
    } else {
        settledResult?.cleanWindowCoverage ?: frozenCleanCoverage
    }
    val displayRespRate = if (phase == RawPpgSpotPhase.MEASURING) {
        rawPpgState.respiratoryRateBrpm
    } else {
        settledResult?.respiratoryRateBrpm
    }

    Dialog(
        onDismissRequest = {
            if (phase == RawPpgSpotPhase.MEASURING) finishAndPersist() else onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            shape = RoundedCornerShape(24.dp),
            color = PulseColors.card,
            tonalElevation = 8.dp,
            border = androidx.compose.foundation.BorderStroke(1.dp, PulseColors.borderStrong),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.raw_ppg_dialog_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = PulseColors.textPrimary,
                        )
                        Text(
                            text = stringResource(R.string.raw_ppg_dialog_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = PulseColors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(PulseColors.cardSoft)
                                .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(999.dp))
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = when (phase) {
                                    RawPpgSpotPhase.IDLE -> stringResource(R.string.raw_ppg_status_ready)
                                    RawPpgSpotPhase.MEASURING -> stringResource(R.string.raw_ppg_seconds_remaining, remainingSeconds)
                                    RawPpgSpotPhase.FINISHED -> stringResource(R.string.raw_ppg_status_finished)
                                },
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (phase == RawPpgSpotPhase.MEASURING) PulseColors.info else PulseColors.textSecondary,
                            )
                        }
                        Spacer(Modifier.width(2.dp))
                        IconButton(onClick = { showGuide = !showGuide }) {
                            Icon(
                                imageVector = Icons.Outlined.Info,
                                contentDescription = stringResource(R.string.raw_ppg_info_desc),
                                tint = if (showGuide) PulseColors.accent else PulseColors.textSecondary,
                            )
                        }
                        IconButton(
                            onClick = {
                                if (phase == RawPpgSpotPhase.MEASURING) finishAndPersist() else onDismiss()
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(R.string.raw_ppg_close_desc),
                                tint = PulseColors.textSecondary,
                            )
                        }
                    }
                }

                // 30s / 60s sampling duration toggle (selectable prior to lock-in)
                if (!startFailed) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(PulseColors.cardSoft)
                            .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.raw_ppg_duration_label),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = PulseColors.textPrimary,
                            )
                            Text(
                                text = if (canSelectDuration) {
                                    stringResource(R.string.raw_ppg_duration_hint)
                                } else {
                                    stringResource(R.string.raw_ppg_duration_locked, selectedDurationSeconds)
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = PulseColors.textMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            val durationOptions = listOf(
                                RawPpgSpotSettler.SPOT_DURATION_SECONDS,
                                RawPpgSpotSettler.EXTENDED_SPOT_DURATION_SECONDS,
                            )
                            for (option in durationOptions) {
                                val selected = selectedDurationSeconds == option
                                val bgColor = when {
                                    selected && canSelectDuration -> PulseColors.accent
                                    selected -> PulseColors.elevated
                                    else -> PulseColors.secondaryBackground
                                }
                                val borderColor = when {
                                    selected && canSelectDuration -> PulseColors.accent
                                    selected -> PulseColors.borderStrong
                                    else -> PulseColors.borderSubtle
                                }
                                val textColor = when {
                                    selected && canSelectDuration -> Color.White
                                    selected -> PulseColors.textPrimary
                                    canSelectDuration -> PulseColors.textSecondary
                                    else -> PulseColors.textMuted
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(bgColor)
                                        .border(1.dp, borderColor, RoundedCornerShape(999.dp))
                                        .then(
                                            if (canSelectDuration && !selected) {
                                                Modifier.clickable {
                                                    if (phase == RawPpgSpotPhase.MEASURING) {
                                                        val elapsed = (selectedDurationSeconds - remainingSeconds).coerceAtLeast(0)
                                                        selectedDurationSeconds = option
                                                        remainingSeconds = (option - elapsed).coerceAtLeast(1)
                                                    } else {
                                                        selectedDurationSeconds = option
                                                        remainingSeconds = option
                                                    }
                                                }
                                            } else {
                                                Modifier
                                            }
                                        )
                                        .padding(horizontal = 12.dp, vertical = 5.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.raw_ppg_duration_option, option),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        color = textColor,
                                    )
                                }
                            }
                        }
                    }

                    // 25 Hz / 100 Hz sample rate toggle (default 100 Hz for HRV precision)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(PulseColors.cardSoft)
                            .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val activeRateHz = if (phase == RawPpgSpotPhase.MEASURING) {
                            rawPpgState.effectiveSampleRateHz.toInt()
                        } else {
                            selectedSampleRateHz
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.raw_ppg_rate_label),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = PulseColors.textPrimary,
                            )
                            Text(
                                text = stringResource(R.string.raw_ppg_rate_hint_hrv, activeRateHz),
                                style = MaterialTheme.typography.labelSmall,
                                color = PulseColors.textMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (rate in listOf(25, 100)) {
                                val selected = selectedSampleRateHz == rate
                                val bgColor = when {
                                    selected && canSelectConfig -> PulseColors.accent
                                    selected -> PulseColors.elevated
                                    else -> PulseColors.secondaryBackground
                                }
                                val borderColor = when {
                                    selected && canSelectConfig -> PulseColors.accent
                                    selected -> PulseColors.borderStrong
                                    else -> PulseColors.borderSubtle
                                }
                                val textColor = when {
                                    selected && canSelectConfig -> Color.White
                                    selected -> PulseColors.textPrimary
                                    canSelectConfig -> PulseColors.textSecondary
                                    else -> PulseColors.textMuted
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(bgColor)
                                        .border(1.dp, borderColor, RoundedCornerShape(999.dp))
                                        .clickable(enabled = canSelectConfig && !selected) {
                                            selectedSampleRateHz = rate
                                        }
                                        .padding(horizontal = 12.dp, vertical = 5.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.raw_ppg_rate_option, rate),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        color = textColor,
                                    )
                                }
                            }
                        }
                    }
                }

                // Status / Lock-in / SQI Banner
                when {
                    phase == RawPpgSpotPhase.IDLE -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(PulseColors.cardSoft)
                                .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(14.dp))
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.raw_ppg_ready_title),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = PulseColors.textPrimary,
                            )
                            Text(
                                text = stringResource(R.string.raw_ppg_ready_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = PulseColors.textSecondary,
                            )
                        }
                    }

                    phase == RawPpgSpotPhase.MEASURING && !rawPpgState.isLocked -> {
                        val lockElapsed = maxOf(
                            selectedDurationSeconds - remainingSeconds,
                            rawPpgState.elapsedSeconds.toInt(),
                        ).coerceIn(0, 6)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(PulseColors.cardSoft)
                                .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(14.dp))
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = PulseColors.info,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.raw_ppg_locking_title),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = PulseColors.textPrimary,
                                )
                                Text(
                                    text = stringResource(R.string.raw_ppg_locking_subtitle, lockElapsed),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = PulseColors.textSecondary,
                                )
                            }
                        }
                    }

                    phase == RawPpgSpotPhase.MEASURING -> {
                        val sqiValueText = rawPpgState.sqi?.let {
                            String.format(Locale.US, "%.2f", it)
                        } ?: "--"
                        val sqiText = stringResource(R.string.raw_ppg_sqi_label, sqiValueText)
                        val indicatorColor = if (isArtifact) PulseColors.danger else PulseColors.success
                        val statusText = if (isArtifact) {
                            stringResource(R.string.raw_ppg_motion_detected)
                        } else {
                            stringResource(R.string.raw_ppg_signal_good)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    if (isArtifact) PulseColors.danger.copy(alpha = 0.14f)
                                    else PulseColors.success.copy(alpha = 0.12f)
                                )
                                .border(
                                    1.dp,
                                    indicatorColor.copy(alpha = 0.45f),
                                    RoundedCornerShape(14.dp),
                                )
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(11.dp)
                                        .clip(CircleShape)
                                        .background(indicatorColor),
                                )
                                Text(
                                    text = statusText,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (isArtifact) PulseColors.danger else PulseColors.success,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = sqiText,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = indicatorColor,
                            )
                        }
                    }

                    else -> {
                        val bannerColor = when {
                            startFailed || disconnectedDuringRun || wearRejectedDuringRun || settledResult == null -> PulseColors.warning
                            else -> PulseColors.success
                        }
                        val summaryTitle = when {
                            startFailed -> stringResource(R.string.raw_ppg_summary_no_ring)
                            sensorFaultDuringRun && settledResult == null -> stringResource(R.string.raw_ppg_summary_sensor_fault)
                            wearRejectedDuringRun && settledResult == null -> stringResource(R.string.raw_ppg_summary_not_worn)
                            disconnectedDuringRun && settledResult == null -> stringResource(R.string.raw_ppg_summary_disconnected)
                            settledResult == null -> stringResource(R.string.raw_ppg_summary_insufficient)
                            savedToRoom && savedWithHrv -> stringResource(R.string.raw_ppg_summary_saved)
                            savedToRoom -> stringResource(R.string.raw_ppg_summary_saved_hr_only)
                            else -> stringResource(R.string.raw_ppg_summary_done_beats, settledResult?.totalBeats ?: 0)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(bannerColor.copy(alpha = 0.12f))
                                .border(1.dp, bannerColor.copy(alpha = 0.4f), RoundedCornerShape(14.dp))
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(bannerColor),
                            )
                            Text(
                                text = summaryTitle,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = PulseColors.textPrimary,
                            )
                        }
                    }
                }

                // Live 5s filtered Green PPG waveform Canvas (frozen on finish before release())
                val displayWaveform = if (phase == RawPpgSpotPhase.MEASURING) {
                    rawPpgState.recentWaveform
                } else {
                    frozenWaveform
                }
                val displayTotalBeats = if (phase == RawPpgSpotPhase.MEASURING) {
                    rawPpgState.totalBeats
                } else {
                    frozenTotalBeats
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.raw_ppg_waveform_title),
                            style = MaterialTheme.typography.labelMedium,
                            color = PulseColors.textSecondary,
                        )
                        Text(
                            text = stringResource(R.string.raw_ppg_beats_count, displayTotalBeats),
                            style = MaterialTheme.typography.labelMedium,
                            color = PulseColors.textMuted,
                        )
                    }
                    val waveColor = when {
                        phase == RawPpgSpotPhase.FINISHED -> PulseColors.textSecondary
                        !rawPpgState.isLocked -> PulseColors.info
                        isArtifact -> PulseColors.danger
                        else -> PulseColors.success
                    }
                    PpgWaveformCanvas(
                        samples = displayWaveform,
                        strokeColor = waveColor,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(140.dp),
                    )
                }

                // Interpolated HR / RMSSD / SDNN metrics
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RawPpgMetricTile(
                        label = stringResource(R.string.raw_ppg_metric_hr),
                        sublabel = stringResource(R.string.raw_ppg_metric_hr_hint),
                        value = displayHr?.let { String.format(Locale.US, "%.1f", it) } ?: "--",
                        unit = stringResource(R.string.unit_bpm),
                        accent = PulseColors.heartRate,
                        modifier = Modifier.weight(1f),
                    )
                    RawPpgMetricTile(
                        label = stringResource(R.string.raw_ppg_metric_rmssd),
                        sublabel = stringResource(R.string.raw_ppg_metric_rmssd_hint),
                        value = displayRmssd?.let { String.format(Locale.US, "%.1f", it) } ?: "--",
                        unit = stringResource(R.string.unit_ms),
                        accent = PulseColors.hrv,
                        modifier = Modifier.weight(1f),
                    )
                    RawPpgMetricTile(
                        label = stringResource(R.string.raw_ppg_metric_sdnn),
                        sublabel = stringResource(R.string.raw_ppg_metric_sdnn_hint),
                        value = displaySdnn?.let { String.format(Locale.US, "%.1f", it) } ?: "--",
                        unit = stringResource(R.string.unit_ms),
                        accent = PulseColors.accent,
                        modifier = Modifier.weight(1f),
                    )
                }

                // Secondary HRV & Signal Quality row: pNN50 / Mean IBI / Clean SQI coverage
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RawPpgMetricTile(
                        label = stringResource(R.string.raw_ppg_metric_pnn50),
                        sublabel = stringResource(R.string.raw_ppg_metric_pnn50_hint),
                        value = displayPnn50?.let { String.format(Locale.US, "%.1f", it) } ?: "--",
                        unit = stringResource(R.string.raw_ppg_unit_percent),
                        accent = PulseColors.hrv,
                        modifier = Modifier.weight(1f),
                    )
                    RawPpgMetricTile(
                        label = stringResource(R.string.raw_ppg_metric_mean_ibi),
                        sublabel = stringResource(R.string.raw_ppg_metric_mean_ibi_hint),
                        value = displayMeanIbi?.let { String.format(Locale.US, "%.0f", it) } ?: "--",
                        unit = stringResource(R.string.unit_ms),
                        accent = PulseColors.info,
                        modifier = Modifier.weight(1f),
                    )
                    RawPpgMetricTile(
                        label = stringResource(R.string.raw_ppg_metric_clean_coverage),
                        sublabel = stringResource(R.string.raw_ppg_metric_clean_coverage_hint),
                        value = displayCleanCoverage?.let { String.format(Locale.US, "%.0f", it * 100.0) } ?: "--",
                        unit = stringResource(R.string.raw_ppg_unit_percent),
                        accent = PulseColors.success,
                        modifier = Modifier.weight(1f),
                    )
                }

                // On-device Respiratory Rate row (RSA + IR baseline modulation, 0.12–0.45 Hz)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(PulseColors.cardSoft)
                        .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(14.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.raw_ppg_metric_resp),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = PulseColors.textPrimary,
                        )
                        Text(
                            text = stringResource(R.string.raw_ppg_metric_resp_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = PulseColors.textMuted,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = displayRespRate?.let { String.format(Locale.US, "%.1f", it) } ?: "--",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = if (displayRespRate != null) PulseColors.spo2 else PulseColors.textMuted,
                        )
                        Text(
                            text = stringResource(R.string.raw_ppg_unit_brpm),
                            style = MaterialTheme.typography.labelSmall,
                            color = PulseColors.textSecondary,
                            modifier = Modifier.padding(bottom = 3.dp),
                        )
                    }
                }

                AnimatedVisibility(visible = showGuide) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(PulseColors.cardSoft)
                            .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(14.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.raw_ppg_guide_title),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = PulseColors.textPrimary,
                        )
                        Text(
                            text = stringResource(R.string.raw_ppg_guide_hr),
                            style = MaterialTheme.typography.bodySmall,
                            color = PulseColors.textSecondary,
                        )
                        Text(
                            text = stringResource(R.string.raw_ppg_guide_rmssd),
                            style = MaterialTheme.typography.bodySmall,
                            color = PulseColors.textSecondary,
                        )
                        Text(
                            text = stringResource(R.string.raw_ppg_guide_sdnn),
                            style = MaterialTheme.typography.bodySmall,
                            color = PulseColors.textSecondary,
                        )
                        Text(
                            text = stringResource(R.string.raw_ppg_guide_pnn50),
                            style = MaterialTheme.typography.bodySmall,
                            color = PulseColors.textSecondary,
                        )
                        Text(
                            text = stringResource(R.string.raw_ppg_guide_mean_ibi),
                            style = MaterialTheme.typography.bodySmall,
                            color = PulseColors.textSecondary,
                        )
                        Text(
                            text = stringResource(R.string.raw_ppg_guide_resp),
                            style = MaterialTheme.typography.bodySmall,
                            color = PulseColors.textSecondary,
                        )
                        Text(
                            text = stringResource(R.string.raw_ppg_guide_sqi_led),
                            style = MaterialTheme.typography.bodySmall,
                            color = PulseColors.textSecondary,
                        )
                    }
                }

                // Progress + Action button
                when (phase) {
                    RawPpgSpotPhase.IDLE -> {
                        Button(
                            onClick = { startMeasurement() },
                            enabled = rawPpgState.isConnected && rawPpgState.isSupported,
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = PulseColors.accent,
                                contentColor = Color.White,
                            ),
                        ) {
                            Text(stringResource(R.string.raw_ppg_start_measurement))
                        }
                    }

                    RawPpgSpotPhase.MEASURING -> {
                        val progress = (
                            (selectedDurationSeconds - remainingSeconds).toFloat() /
                                selectedDurationSeconds.toFloat()
                            ).coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(999.dp)),
                            color = if (isArtifact) PulseColors.danger else PulseColors.success,
                            trackColor = PulseColors.cardSoft,
                        )
                        Button(
                            onClick = { finishAndPersist() },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = PulseColors.elevated,
                                contentColor = PulseColors.textPrimary,
                            ),
                        ) {
                            Text(stringResource(R.string.raw_ppg_stop_and_settle))
                        }
                    }

                    RawPpgSpotPhase.FINISHED -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = { startMeasurement() },
                                enabled = rawPpgState.isConnected && rawPpgState.isSupported,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.raw_ppg_measure_again))
                            }
                            Button(
                                onClick = onDismiss,
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = PulseColors.accent,
                                    contentColor = Color.White,
                                ),
                            ) {
                                Text(stringResource(R.string.raw_ppg_done))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PpgWaveformCanvas(
    samples: List<Float>,
    strokeColor: Color,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(PulseColors.secondaryBackground)
            .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(14.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp, vertical = 12.dp),
        ) {
            val w = size.width
            val h = size.height
            val midY = h / 2f
            val gridDash = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)

            drawLine(
                color = PulseColors.borderSubtle,
                start = Offset(0f, h * 0.25f),
                end = Offset(w, h * 0.25f),
                strokeWidth = 1.dp.toPx(),
                pathEffect = gridDash,
            )
            drawLine(
                color = PulseColors.borderStrong,
                start = Offset(0f, midY),
                end = Offset(w, midY),
                strokeWidth = 1.dp.toPx(),
                pathEffect = gridDash,
            )
            drawLine(
                color = PulseColors.borderSubtle,
                start = Offset(0f, h * 0.75f),
                end = Offset(w, h * 0.75f),
                strokeWidth = 1.dp.toPx(),
                pathEffect = gridDash,
            )

            if (samples.size < 2) return@Canvas

            var maxAbs = 20f
            for (v in samples) {
                val av = abs(v)
                if (av.isFinite() && av > maxAbs) maxAbs = av
            }
            val scaleHalf = maxAbs * 1.15f
            val capacity = maxOf(PpgDspEngine.DEFAULT_WAVEFORM_WINDOW_SAMPLES, samples.size)
            val startOffset = capacity - samples.size
            val denom = (capacity - 1).coerceAtLeast(1).toFloat()

            val path = Path()
            var lastX = 0f
            var lastY = midY
            samples.forEachIndexed { index, value ->
                val x = ((startOffset + index).toFloat() / denom) * w
                val norm = (value / scaleHalf).coerceIn(-1f, 1f)
                val y = midY - norm * (h * 0.46f)
                if (index == 0) {
                    path.moveTo(x, y)
                } else {
                    path.lineTo(x, y)
                }
                lastX = x
                lastY = y
            }

            drawPath(
                path = path,
                color = strokeColor,
                style = Stroke(
                    width = 2.5.dp.toPx(),
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                ),
            )
            drawCircle(
                color = strokeColor,
                radius = 4.dp.toPx(),
                center = Offset(lastX, lastY),
            )
        }
        if (samples.size < 2) {
            Text(
                text = stringResource(R.string.raw_ppg_waiting_waveform),
                style = MaterialTheme.typography.bodySmall,
                color = PulseColors.textMuted,
            )
        }
    }
}

@Composable
private fun RawPpgMetricTile(
    label: String,
    sublabel: String,
    value: String,
    unit: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(PulseColors.cardSoft)
            .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(14.dp))
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = PulseColors.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = if (value == "--") PulseColors.textMuted else accent,
            )
            Text(
                text = unit,
                style = MaterialTheme.typography.labelSmall,
                color = PulseColors.textMuted,
                modifier = Modifier.padding(bottom = 2.dp),
            )
        }
        Text(
            text = sublabel,
            style = MaterialTheme.typography.labelSmall,
            color = PulseColors.textMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
