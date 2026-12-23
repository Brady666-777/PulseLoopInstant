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
import androidx.compose.material.icons.outlined.Tune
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
import androidx.compose.runtime.mutableDoubleStateOf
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
import com.pulseloop.ring.RawPpgMode
import com.pulseloop.ring.RawPpgStreamController
import com.pulseloop.ring.RawSpo2DspEngine
import com.pulseloop.ring.RawSpo2SpotSettler
import com.pulseloop.ring.RawSpo2SpotSnapshot
import com.pulseloop.settings.RawSpo2CalibrationPrefs
import com.pulseloop.ui.theme.PulseColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

private enum class RawSpo2SpotPhase {
    IDLE,
    MEASURING,
    FINISHED,
}

@Composable
fun RawSpo2SpotDialog(
    rawPpgController: RawPpgStreamController,
    db: PulseLoopDatabase?,
    onSaved: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val calibrationPrefs = remember(context) { RawSpo2CalibrationPrefs(context) }
    val rawPpgState by rawPpgController.state.collectAsState()

    var phase by remember { mutableStateOf(RawSpo2SpotPhase.IDLE) }
    var selectedDurationSeconds by remember { mutableIntStateOf(RawSpo2SpotSettler.SPOT_DURATION_SECONDS) }
    var selectedSampleRateHz by remember { mutableIntStateOf(25) }
    var remainingSeconds by remember { mutableIntStateOf(RawSpo2SpotSettler.SPOT_DURATION_SECONDS) }
    var timerRunId by remember { mutableIntStateOf(0) }
    var settledResult by remember { mutableStateOf<RawSpo2SpotSnapshot?>(null) }
    var savedToRoom by remember { mutableStateOf(false) }
    var frozenIrWaveform by remember { mutableStateOf<List<Float>>(emptyList()) }
    var frozenRedWaveform by remember { mutableStateOf<List<Float>>(emptyList()) }
    var frozenCleanWindows by remember { mutableIntStateOf(0) }
    var frozenCleanCoverage by remember { mutableStateOf<Double?>(null) }
    var startFailed by remember { mutableStateOf(false) }
    var disconnectedDuringRun by remember { mutableStateOf(false) }
    var wearRejectedDuringRun by remember { mutableStateOf(false) }
    var sensorFaultDuringRun by remember { mutableStateOf(false) }
    var completedOnce by remember { mutableStateOf(false) }
    var showGuide by remember { mutableStateOf(false) }
    var showCalibration by remember { mutableStateOf(false) }
    var calibrationOffset by remember { mutableDoubleStateOf(calibrationPrefs.offsetPercent) }
    var settler by remember { mutableStateOf(RawSpo2SpotSettler()) }

    fun applyOffset(newOffset: Double) {
        val clamped = round(RawSpo2DspEngine.clampCalibrationOffset(newOffset) * 2.0) / 2.0
        calibrationOffset = clamped
        calibrationPrefs.offsetPercent = clamped
        rawPpgController.setSpo2CalibrationOffset(clamped)
    }

    fun startMeasurement() {
        rawPpgController.release(RawPpgStreamController.TOKEN_SPOT_SPO2)
        settler = RawSpo2SpotSettler()
        remainingSeconds = selectedDurationSeconds
        settledResult = null
        savedToRoom = false
        frozenIrWaveform = emptyList()
        frozenRedWaveform = emptyList()
        frozenCleanWindows = 0
        frozenCleanCoverage = null
        startFailed = false
        disconnectedDuringRun = false
        wearRejectedDuringRun = false
        sensorFaultDuringRun = false
        completedOnce = false
        rawPpgController.setSpo2CalibrationOffset(calibrationPrefs.offsetPercent)
        val acquired = rawPpgController.acquire(
            token = RawPpgStreamController.TOKEN_SPOT_SPO2,
            mode = RawPpgMode.RED_IR,
            requestedSampleRateHz = selectedSampleRateHz,
        )
        if (!acquired) {
            startFailed = true
            phase = RawSpo2SpotPhase.FINISHED
        } else {
            timerRunId++
            phase = RawSpo2SpotPhase.MEASURING
        }
    }

    fun restartTimerInPlace() {
        if (phase != RawSpo2SpotPhase.MEASURING || startFailed) return
        if (!rawPpgController.resetActiveDsp(RawPpgStreamController.TOKEN_SPOT_SPO2)) return
        settler = RawSpo2SpotSettler()
        remainingSeconds = selectedDurationSeconds
        frozenIrWaveform = emptyList()
        frozenRedWaveform = emptyList()
        frozenCleanWindows = 0
        frozenCleanCoverage = null
        timerRunId++
    }

    fun persistSettled(settled: RawSpo2SpotSnapshot) {
        if (db == null || savedToRoom) return
        val adjusted = settled.copy(
            spo2Percent = RawSpo2DspEngine.ratioToSpo2(settled.ratioR, calibrationOffset),
            calibrationOffsetPercent = calibrationOffset,
        )
        settledResult = adjusted
        scope.launch {
            val entities = RawSpo2SpotSettler.buildMeasurementEntities(adjusted)
            withContext(Dispatchers.IO) {
                for (entity in entities) {
                    db.measurementDao().insert(entity)
                }
            }
            savedToRoom = true
            MqttLivePublisher.publishLive(context)
            onSaved()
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
            frozenIrWaveform = preReleaseState.recentWaveform.toList()
        }
        if (preReleaseState.recentRedWaveform.isNotEmpty()) {
            frozenRedWaveform = preReleaseState.recentRedWaveform.toList()
        }
        val settled = settler.settle(preReleaseState)
        frozenCleanWindows = maxOf(
            preReleaseState.cleanSqiWindowCount,
            frozenCleanWindows,
            settled?.cleanSqiWindowCount ?: 0,
        )
        frozenCleanCoverage = settled?.cleanWindowCoverage
            ?: preReleaseState.cleanWindowCoverage
            ?: frozenCleanCoverage
        settledResult = settled
        disconnectedDuringRun = disconnected
        wearRejectedDuringRun = wearRejected
        sensorFaultDuringRun = sensorFault
        rawPpgController.release(RawPpgStreamController.TOKEN_SPOT_SPO2)
        phase = RawSpo2SpotPhase.FINISHED
        // Only auto-persist to Vitals when calibrated against a reference oximeter; uncalibrated
        // optical estimates stay on-screen with an opt-in Save action so they never skew daily SpO2.
        if (settled != null && settled.isCalibrated && db != null) {
            persistSettled(settled)
        }
    }

    DisposableEffect(rawPpgController) {
        rawPpgController.setSpo2CalibrationOffset(calibrationPrefs.offsetPercent)
        onDispose {
            rawPpgController.release(RawPpgStreamController.TOKEN_SPOT_SPO2)
        }
    }

    LaunchedEffect(rawPpgState, phase, startFailed) {
        if (phase != RawSpo2SpotPhase.MEASURING || startFailed) return@LaunchedEffect
        if (rawPpgState.mode == RawPpgMode.RED_IR) {
            if (rawPpgState.recentWaveform.isNotEmpty()) {
                frozenIrWaveform = rawPpgState.recentWaveform.toList()
            }
            if (rawPpgState.recentRedWaveform.isNotEmpty()) {
                frozenRedWaveform = rawPpgState.recentRedWaveform.toList()
            }
            if (rawPpgState.cleanSqiWindowCount > frozenCleanWindows) {
                frozenCleanWindows = rawPpgState.cleanSqiWindowCount
            }
            if (rawPpgState.cleanWindowCoverage != null) {
                frozenCleanCoverage = rawPpgState.cleanWindowCoverage
            }
            settler.record(rawPpgState)
        }
        if (rawPpgState.wearRejected) {
            finishAndPersist(wearRejected = true, sensorFault = rawPpgState.sensorFault)
            return@LaunchedEffect
        }
        if (!rawPpgState.isConnected || !rawPpgState.isSupported) {
            finishAndPersist(disconnected = true)
        }
    }

    LaunchedEffect(phase, startFailed, timerRunId) {
        if (phase != RawSpo2SpotPhase.MEASURING || startFailed) return@LaunchedEffect
        while (remainingSeconds > 0 && phase == RawSpo2SpotPhase.MEASURING) {
            delay(1000L)
            remainingSeconds = (remainingSeconds - 1).coerceAtLeast(0)
        }
        if (remainingSeconds == 0 && phase == RawSpo2SpotPhase.MEASURING) {
            finishAndPersist()
        }
    }

    val canSelectDuration = phase != RawSpo2SpotPhase.MEASURING || !rawPpgState.isLocked
    val canSelectRate = phase != RawSpo2SpotPhase.MEASURING

    val isLooseFit = phase == RawSpo2SpotPhase.MEASURING &&
        rawPpgState.irPiPercent != null &&
        rawPpgState.irPiPercent!! < RawSpo2DspEngine.MIN_IR_PI_PERCENT
    val isArtifact = rawPpgState.isArtifact ||
        (rawPpgState.sqi != null && rawPpgState.sqi!! < RawSpo2DspEngine.DEFAULT_SQI_THRESHOLD)

    val displayRatioR = if (phase == RawSpo2SpotPhase.MEASURING) {
        rawPpgState.medianRatioR ?: rawPpgState.latestRatioR
    } else {
        settledResult?.ratioR
    }
    val displaySpo2 = if (phase == RawSpo2SpotPhase.MEASURING) {
        rawPpgState.medianSpo2Percent ?: rawPpgState.latestSpo2Percent
    } else {
        settledResult?.let { RawSpo2DspEngine.ratioToSpo2(it.ratioR, calibrationOffset) }
    }
    val displayIrPi = if (phase == RawSpo2SpotPhase.MEASURING) {
        rawPpgState.irPiPercent
    } else {
        settledResult?.irPiPercent
    }
    val displayRedPi = if (phase == RawSpo2SpotPhase.MEASURING) {
        rawPpgState.redPiPercent
    } else {
        settledResult?.redPiPercent
    }
    val displayCleanCoverage = if (phase == RawSpo2SpotPhase.MEASURING) {
        rawPpgState.cleanWindowCoverage
    } else {
        settledResult?.cleanWindowCoverage ?: frozenCleanCoverage
    }
    val displayCleanWindows = if (phase == RawSpo2SpotPhase.MEASURING) {
        rawPpgState.cleanSqiWindowCount
    } else {
        settledResult?.cleanSqiWindowCount ?: frozenCleanWindows
    }
    val isCalibrated = abs(calibrationOffset) >= 0.05

    Dialog(
        onDismissRequest = {
            if (phase == RawSpo2SpotPhase.MEASURING) finishAndPersist() else onDismiss()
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
                            text = stringResource(R.string.raw_spo2_dialog_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = PulseColors.textPrimary,
                        )
                        Text(
                            text = stringResource(R.string.raw_spo2_dialog_subtitle),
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
                                    RawSpo2SpotPhase.IDLE -> stringResource(R.string.raw_ppg_status_ready)
                                    RawSpo2SpotPhase.MEASURING -> stringResource(R.string.raw_ppg_seconds_remaining, remainingSeconds)
                                    RawSpo2SpotPhase.FINISHED -> stringResource(R.string.raw_ppg_status_finished)
                                },
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (phase == RawSpo2SpotPhase.MEASURING) PulseColors.info else PulseColors.textSecondary,
                            )
                        }
                        Spacer(Modifier.width(2.dp))
                        IconButton(onClick = { showCalibration = !showCalibration }) {
                            Icon(
                                imageVector = Icons.Outlined.Tune,
                                contentDescription = stringResource(R.string.raw_spo2_calibration_desc),
                                tint = if (showCalibration || isCalibrated) PulseColors.accent else PulseColors.textSecondary,
                            )
                        }
                        IconButton(onClick = { showGuide = !showGuide }) {
                            Icon(
                                imageVector = Icons.Outlined.Info,
                                contentDescription = stringResource(R.string.raw_ppg_info_desc),
                                tint = if (showGuide) PulseColors.accent else PulseColors.textSecondary,
                            )
                        }
                        IconButton(
                            onClick = {
                                if (phase == RawSpo2SpotPhase.MEASURING) finishAndPersist() else onDismiss()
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

                // 30s / 60s / 90s capture duration + 25 Hz / 100 Hz sample rate selectors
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
                                    stringResource(R.string.raw_spo2_duration_hint)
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
                                RawSpo2SpotSettler.SPOT_DURATION_SECONDS,
                                RawSpo2SpotSettler.EXTENDED_SPOT_DURATION_SECONDS,
                                RawSpo2SpotSettler.LONG_SPOT_DURATION_SECONDS,
                            )
                            for (option in durationOptions) {
                                val selected = selectedDurationSeconds == option
                                val bgColor = when {
                                    selected && canSelectDuration -> PulseColors.spo2
                                    selected -> PulseColors.elevated
                                    else -> PulseColors.secondaryBackground
                                }
                                val borderColor = when {
                                    selected && canSelectDuration -> PulseColors.spo2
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
                                                    if (phase == RawSpo2SpotPhase.MEASURING) {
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
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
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

                    // 25 Hz / 100 Hz sample rate toggle (default 25 Hz for lower optical noise)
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
                        val activeRateHz = if (phase == RawSpo2SpotPhase.MEASURING) {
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
                                text = stringResource(R.string.raw_ppg_rate_hint_spo2, activeRateHz),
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
                                    selected && canSelectRate -> PulseColors.info
                                    selected -> PulseColors.elevated
                                    else -> PulseColors.secondaryBackground
                                }
                                val borderColor = when {
                                    selected && canSelectRate -> PulseColors.info
                                    selected -> PulseColors.borderStrong
                                    else -> PulseColors.borderSubtle
                                }
                                val textColor = when {
                                    selected && canSelectRate -> Color.White
                                    selected -> PulseColors.textPrimary
                                    canSelectRate -> PulseColors.textSecondary
                                    else -> PulseColors.textMuted
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(bgColor)
                                        .border(1.dp, borderColor, RoundedCornerShape(999.dp))
                                        .clickable(enabled = canSelectRate && !selected) {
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
                    phase == RawSpo2SpotPhase.IDLE -> {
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
                                text = stringResource(R.string.raw_spo2_ready_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = PulseColors.textSecondary,
                            )
                        }
                    }

                    phase == RawSpo2SpotPhase.MEASURING && !rawPpgState.isLocked -> {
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
                                    text = stringResource(R.string.raw_spo2_locking_title),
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

                    phase == RawSpo2SpotPhase.MEASURING -> {
                        val sqiValueText = rawPpgState.sqi?.let {
                            String.format(Locale.US, "%.2f", it)
                        } ?: "--"
                        val sqiText = stringResource(R.string.raw_ppg_sqi_label, sqiValueText)
                        val indicatorColor = when {
                            isLooseFit -> PulseColors.warning
                            isArtifact -> PulseColors.danger
                            else -> PulseColors.info
                        }
                        val statusText = when {
                            isLooseFit -> stringResource(R.string.raw_spo2_loose_fit_status)
                            isArtifact -> stringResource(R.string.raw_ppg_motion_detected)
                            else -> stringResource(R.string.raw_spo2_signal_good)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(indicatorColor.copy(alpha = 0.13f))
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
                                    color = indicatorColor,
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
                            !savedToRoom && settledResult?.isCalibrated == false -> PulseColors.info
                            else -> PulseColors.success
                        }
                        val summaryTitle = when {
                            startFailed -> stringResource(R.string.raw_spo2_summary_unavailable)
                            sensorFaultDuringRun && settledResult == null ->
                                stringResource(R.string.raw_ppg_summary_sensor_fault)
                            wearRejectedDuringRun && settledResult == null ->
                                stringResource(R.string.raw_ppg_summary_not_worn)
                            disconnectedDuringRun && settledResult == null ->
                                stringResource(R.string.raw_ppg_summary_disconnected)
                            settledResult == null -> stringResource(R.string.raw_spo2_summary_insufficient)
                            savedToRoom -> stringResource(R.string.raw_spo2_summary_saved)
                            settledResult?.isCalibrated == false ->
                                stringResource(R.string.raw_spo2_summary_uncalibrated_not_saved)
                            else -> stringResource(
                                R.string.raw_spo2_summary_done,
                                settledResult?.cleanSqiWindowCount ?: 0,
                            )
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

                // Low-perfusion positioning hint (IR PI < 0.20%, skipped when loose-fit status banner already shows)
                val lowPerfusion = displayIrPi != null &&
                    displayIrPi < RawSpo2DspEngine.LOW_PERFUSION_IR_PI_PERCENT
                if (lowPerfusion && !isLooseFit && !startFailed) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(PulseColors.warning.copy(alpha = 0.12f))
                            .border(1.dp, PulseColors.warning.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.raw_spo2_low_perfusion_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = PulseColors.warning,
                        )
                    }
                }

                // Dual-trace Red + IR live filtered waveform Canvas
                val displayIrWave = if (phase == RawSpo2SpotPhase.MEASURING) {
                    rawPpgState.recentWaveform
                } else {
                    frozenIrWaveform
                }
                val displayRedWave = if (phase == RawSpo2SpotPhase.MEASURING) {
                    rawPpgState.recentRedWaveform
                } else {
                    frozenRedWaveform
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.raw_spo2_waveform_title),
                            style = MaterialTheme.typography.labelMedium,
                            color = PulseColors.textSecondary,
                        )
                        Text(
                            text = stringResource(R.string.raw_spo2_windows_count, displayCleanWindows),
                            style = MaterialTheme.typography.labelMedium,
                            color = PulseColors.textMuted,
                        )
                    }
                    DualRedIrWaveformCanvas(
                        irSamples = displayIrWave,
                        redSamples = displayRedWave,
                        irColor = if (phase == RawSpo2SpotPhase.FINISHED) PulseColors.textSecondary else PulseColors.info,
                        redColor = if (phase == RawSpo2SpotPhase.FINISHED) PulseColors.textMuted else PulseColors.danger,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(140.dp),
                    )
                }

                // Primary row: Optical SpO2 / Ratio R / Clean SQI
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RawSpo2MetricTile(
                        label = stringResource(R.string.raw_spo2_metric_spo2),
                        sublabel = if (isCalibrated) {
                            stringResource(R.string.raw_spo2_badge_calibrated)
                        } else {
                            stringResource(R.string.raw_spo2_badge_uncalibrated)
                        },
                        value = displaySpo2?.let { String.format(Locale.US, "%.1f", it) } ?: "--",
                        unit = stringResource(R.string.raw_ppg_unit_percent),
                        accent = PulseColors.spo2,
                        modifier = Modifier.weight(1f),
                    )
                    RawSpo2MetricTile(
                        label = stringResource(R.string.raw_spo2_metric_ratio_r),
                        sublabel = stringResource(R.string.raw_spo2_metric_ratio_r_hint),
                        value = displayRatioR?.let { String.format(Locale.US, "%.3f", it) } ?: "--",
                        unit = "",
                        accent = PulseColors.accent,
                        modifier = Modifier.weight(1f),
                    )
                    RawSpo2MetricTile(
                        label = stringResource(R.string.raw_ppg_metric_clean_coverage),
                        sublabel = stringResource(R.string.raw_ppg_metric_clean_coverage_hint),
                        value = displayCleanCoverage?.let { String.format(Locale.US, "%.0f", it * 100.0) } ?: "--",
                        unit = stringResource(R.string.raw_ppg_unit_percent),
                        accent = PulseColors.success,
                        modifier = Modifier.weight(1f),
                    )
                }

                // Secondary optical diagnostics: IR PI / Red PI / Calibration Offset
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RawSpo2MetricTile(
                        label = stringResource(R.string.raw_spo2_metric_ir_pi),
                        sublabel = stringResource(R.string.raw_spo2_metric_pi_hint),
                        value = displayIrPi?.let { String.format(Locale.US, "%.2f", it) } ?: "--",
                        unit = stringResource(R.string.raw_ppg_unit_percent),
                        accent = PulseColors.info,
                        modifier = Modifier.weight(1f),
                    )
                    RawSpo2MetricTile(
                        label = stringResource(R.string.raw_spo2_metric_red_pi),
                        sublabel = stringResource(R.string.raw_spo2_metric_pi_hint),
                        value = displayRedPi?.let { String.format(Locale.US, "%.2f", it) } ?: "--",
                        unit = stringResource(R.string.raw_ppg_unit_percent),
                        accent = PulseColors.danger,
                        modifier = Modifier.weight(1f),
                    )
                    RawSpo2MetricTile(
                        label = stringResource(R.string.raw_spo2_metric_offset),
                        sublabel = stringResource(R.string.raw_spo2_metric_offset_hint),
                        value = String.format(Locale.US, "%+.1f", calibrationOffset),
                        unit = stringResource(R.string.raw_ppg_unit_percent),
                        accent = if (isCalibrated) PulseColors.accent else PulseColors.textSecondary,
                        modifier = Modifier.weight(1f),
                    )
                }

                // Optional single-point calibration offset control (collapsed by default)
                AnimatedVisibility(visible = showCalibration) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(PulseColors.cardSoft)
                            .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(14.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.raw_spo2_calibration_title),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = PulseColors.textPrimary,
                        )
                        Text(
                            text = stringResource(R.string.raw_spo2_calibration_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = PulseColors.textSecondary,
                        )
                        if (displayRatioR != null) {
                            val uncalibratedSpo2 = RawSpo2DspEngine.ratioToSpo2(displayRatioR, 0.0)
                            Text(
                                text = stringResource(R.string.raw_spo2_calibration_quick_label),
                                style = MaterialTheme.typography.labelMedium,
                                color = PulseColors.textSecondary,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                for (target in listOf(97, 98, 99)) {
                                    CalibrationStepChip(
                                        text = stringResource(R.string.raw_spo2_calibration_align, target),
                                        onClick = { applyOffset(target.toDouble() - uncalibratedSpo2) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CalibrationStepChip(
                                text = "-0.5%",
                                onClick = { applyOffset(calibrationOffset - 0.5) },
                                modifier = Modifier.weight(1f),
                            )
                            CalibrationStepChip(
                                text = "+0.5%",
                                onClick = { applyOffset(calibrationOffset + 0.5) },
                                modifier = Modifier.weight(1f),
                            )
                            CalibrationStepChip(
                                text = stringResource(R.string.raw_spo2_calibration_reset),
                                onClick = { applyOffset(0.0) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                // Optical SpO2 Guide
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
                            text = stringResource(R.string.raw_spo2_guide_title),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = PulseColors.textPrimary,
                        )
                        Text(
                            text = stringResource(R.string.raw_spo2_guide_principle),
                            style = MaterialTheme.typography.bodySmall,
                            color = PulseColors.textSecondary,
                        )
                        Text(
                            text = stringResource(R.string.raw_spo2_guide_uncalibrated),
                            style = MaterialTheme.typography.bodySmall,
                            color = PulseColors.textSecondary,
                        )
                        Text(
                            text = stringResource(R.string.raw_spo2_guide_restore),
                            style = MaterialTheme.typography.bodySmall,
                            color = PulseColors.textSecondary,
                        )
                    }
                }

                // Progress + Action button
                when (phase) {
                    RawSpo2SpotPhase.IDLE -> {
                        Button(
                            onClick = { startMeasurement() },
                            enabled = rawPpgState.isConnected && rawPpgState.isSupported,
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = PulseColors.spo2,
                                contentColor = Color.White,
                            ),
                        ) {
                            Text(stringResource(R.string.raw_ppg_start_measurement))
                        }
                    }

                    RawSpo2SpotPhase.MEASURING -> {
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
                            color = if (isArtifact) PulseColors.danger else PulseColors.spo2,
                            trackColor = PulseColors.cardSoft,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OutlinedButton(
                                onClick = { restartTimerInPlace() },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = stringResource(R.string.raw_spo2_restart_timer),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Button(
                                onClick = { finishAndPersist() },
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = PulseColors.elevated,
                                    contentColor = PulseColors.textPrimary,
                                ),
                            ) {
                                Text(
                                    text = stringResource(R.string.raw_ppg_stop_and_settle),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    RawSpo2SpotPhase.FINISHED -> {
                        val pendingSave = settledResult
                        if (pendingSave != null && !savedToRoom && db != null) {
                            OutlinedButton(
                                onClick = { persistSettled(pendingSave) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.raw_spo2_save_anyway))
                            }
                        }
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
private fun CalibrationStepChip(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(PulseColors.secondaryBackground)
            .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = PulseColors.textPrimary,
        )
    }
}

@Composable
private fun DualRedIrWaveformCanvas(
    irSamples: List<Float>,
    redSamples: List<Float>,
    irColor: Color,
    redColor: Color,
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

            fun drawTrace(samples: List<Float>, color: Color, strokeDp: Float) {
                if (samples.size < 2) return
                var maxAbs = 20f
                for (v in samples) {
                    val av = abs(v)
                    if (av.isFinite() && av > maxAbs) maxAbs = av
                }
                val scaleHalf = maxAbs * 1.15f
                val capacity = maxOf(RawSpo2DspEngine.DEFAULT_WAVEFORM_WINDOW_SAMPLES, samples.size)
                val startOffset = capacity - samples.size
                val denom = (capacity - 1).coerceAtLeast(1).toFloat()

                val path = Path()
                var lastX = 0f
                var lastY = midY
                samples.forEachIndexed { index, value ->
                    val x = ((startOffset + index).toFloat() / denom) * w
                    val norm = (value / scaleHalf).coerceIn(-1f, 1f)
                    val y = midY - norm * (h * 0.44f)
                    if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    lastX = x
                    lastY = y
                }
                drawPath(
                    path = path,
                    color = color,
                    style = Stroke(
                        width = strokeDp.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )
                drawCircle(
                    color = color,
                    radius = 3.5.dp.toPx(),
                    center = Offset(lastX, lastY),
                )
            }

            drawTrace(irSamples, irColor, 2.2f)
            drawTrace(redSamples, redColor, 2.2f)
        }
        if (irSamples.size < 2 && redSamples.size < 2) {
            Text(
                text = stringResource(R.string.raw_spo2_waiting_waveform),
                style = MaterialTheme.typography.bodySmall,
                color = PulseColors.textMuted,
            )
        }
    }
}

@Composable
private fun RawSpo2MetricTile(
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
            if (unit.isNotEmpty()) {
                Text(
                    text = unit,
                    style = MaterialTheme.typography.labelSmall,
                    color = PulseColors.textMuted,
                    modifier = Modifier.padding(bottom = 2.dp),
                )
            }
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
