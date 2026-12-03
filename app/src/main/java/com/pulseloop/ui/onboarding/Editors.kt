package com.pulseloop.ui.onboarding

import com.pulseloop.R
import com.pulseloop.util.L10n
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.DirectionsRun
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pulseloop.settings.UnitSystem
import com.pulseloop.ui.components.SectionHeaderCaps
import com.pulseloop.ui.theme.PulseColors
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Ported from ProfileEditorView.swift + GoalEditorView.swift (iOS #48).
 * Reusable profile/goal editors shared between onboarding and Settings.
 */

// MARK: - ProfileEditor

@Composable
fun ProfileEditor(
    draft: ProfileDraft,
    onDraftChange: (ProfileDraft) -> Unit,
    modifier: Modifier = Modifier,
    showUnits: Boolean = true,
) {
    var activePicker by remember { mutableStateOf<ProfilePickerKind?>(null) }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (showUnits) {
            SectionHeaderCaps(stringResource(R.string.physiology_units))
            FormCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        stringResource(R.string.editor_measurement_units),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = PulseColors.textPrimary,
                    )
                    SegmentedRow(
                        options = listOf(stringResource(R.string.units_metric), stringResource(R.string.units_imperial)),
                        selectedIndex = if (draft.units == UnitSystem.METRIC) 0 else 1,
                        onSelect = { index ->
                            onDraftChange(draft.copy(units = if (index == 0) UnitSystem.METRIC else UnitSystem.IMPERIAL))
                        },
                    )
                }
            }
        }

        SectionHeaderCaps(stringResource(R.string.editor_identity))
        FormCard {
            Column {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 44.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        stringResource(R.string.editor_name),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = PulseColors.textPrimary,
                    )
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        if (draft.name.isEmpty()) {
                            Text(stringResource(R.string.editor_optional), fontSize = 14.sp, color = PulseColors.textMuted)
                        }
                        BasicTextField(
                            value = draft.name,
                            onValueChange = { onDraftChange(draft.copy(name = it)) },
                            singleLine = true,
                            textStyle = TextStyle(
                                fontSize = 14.sp,
                                color = PulseColors.textPrimary,
                                textAlign = TextAlign.End,
                            ),
                            cursorBrush = SolidColor(PulseColors.accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                HorizontalDivider(color = PulseColors.borderSubtle)

                Column(
                    Modifier.padding(vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        stringResource(R.string.editor_sex),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = PulseColors.textPrimary,
                    )
                    SegmentedRow(
                        options = listOf(stringResource(R.string.tristate_not_set), stringResource(R.string.sex_female), stringResource(R.string.sex_male), stringResource(R.string.sex_other)),
                        selectedIndex = when (draft.sex?.lowercase()) {
                            "female" -> 1
                            "male" -> 2
                            "other" -> 3
                            else -> 0
                        },
                        onSelect = { index ->
                            onDraftChange(
                                draft.copy(sex = when (index) {
                                    1 -> "female"
                                    2 -> "male"
                                    3 -> "other"
                                    else -> null
                                }),
                            )
                        },
                    )
                }
            }
        }

        SectionHeaderCaps(stringResource(R.string.editor_body_metrics), action = {
            Text(stringResource(R.string.editor_optional), fontSize = 12.sp, color = PulseColors.textMuted)
        })
        FormCard {
            Column {
                PickerRow(
                    title = stringResource(R.string.editor_age),
                    value = draft.age?.let { L10n.plural(R.plurals.age_years, it, it) },
                    onClick = { activePicker = ProfilePickerKind.AGE },
                )
                HorizontalDivider(color = PulseColors.borderSubtle)
                PickerRow(
                    title = stringResource(R.string.editor_height),
                    value = heightLabel(draft),
                    onClick = { activePicker = ProfilePickerKind.HEIGHT },
                )
                HorizontalDivider(color = PulseColors.borderSubtle)
                PickerRow(
                    title = stringResource(R.string.editor_weight),
                    value = weightLabel(draft),
                    onClick = { activePicker = ProfilePickerKind.WEIGHT },
                )
            }
        }
    }

    when (activePicker) {
        ProfilePickerKind.AGE -> NumberPickerSheet(
            title = stringResource(R.string.editor_age),
            values = (13..100).toList(),
            initialValue = draft.age,
            fallback = 30,
            label = { L10n.plural(R.plurals.age_years, it, it) },
            onSave = { onDraftChange(draft.copy(age = it)) },
            onDismiss = { activePicker = null },
        )
        ProfilePickerKind.HEIGHT -> NumberPickerSheet(
            title = stringResource(R.string.editor_height),
            values = if (draft.units == UnitSystem.METRIC) (120..220).toList() else (48..87).toList(),
            initialValue = draft.heightDisplayValue,
            fallback = if (draft.units == UnitSystem.METRIC) 175 else 69,
            label = { value ->
                if (draft.units == UnitSystem.METRIC) L10n.get(R.string.value_cm, value) else "${value / 12}' ${value % 12}\""
            },
            onSave = { onDraftChange(draft.settingHeight(it)) },
            onDismiss = { activePicker = null },
        )
        ProfilePickerKind.WEIGHT -> WeightWheelPickerSheet(
            title = stringResource(R.string.editor_weight),
            initialValue = draft.weightDisplayValue,
            fallback = if (draft.units == UnitSystem.METRIC) 70.0 else 154.0,
            unit = if (draft.units == UnitSystem.METRIC) stringResource(R.string.unit_kg) else stringResource(R.string.unit_lb),
            validRange = if (draft.units == UnitSystem.METRIC) 35.0..250.0 else 77.0..551.0,
            onSave = { onDraftChange(draft.settingWeight(it)) },
            onDismiss = { activePicker = null },
        )
        null -> {}
    }
}

private enum class ProfilePickerKind { AGE, HEIGHT, WEIGHT }

private fun heightLabel(draft: ProfileDraft): String? {
    val value = draft.heightDisplayValue ?: return null
    return if (draft.units == UnitSystem.METRIC) L10n.get(R.string.value_cm, value) else "${value / 12}' ${value % 12}\""
}

private fun weightLabel(draft: ProfileDraft): String? {
    val value = draft.weightDisplayValue ?: return null
    return "${LocalizedDecimalInput.format(value)} ${if (draft.units == UnitSystem.METRIC) L10n.get(R.string.unit_kg) else L10n.get(R.string.unit_lb)}"
}

@Composable
private fun FormCard(content: @Composable () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(PulseColors.card)
            .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(18.dp))
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        content()
    }
}

@Composable
private fun SegmentedRow(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(PulseColors.cardSoft)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        options.forEachIndexed { index, option ->
            val selected = index == selectedIndex
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (selected) PulseColors.accent else Color.Transparent)
                    .clickable { onSelect(index) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    option,
                    fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (selected) Color.White else PulseColors.textSecondary,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun PickerRow(title: String, value: String?, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            title,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = PulseColors.textPrimary,
        )
        Spacer(Modifier.weight(1f))
        Text(
            value ?: stringResource(R.string.tristate_not_set),
            fontSize = 14.sp,
            color = if (value == null) PulseColors.textMuted else PulseColors.textSecondary,
        )
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = PulseColors.textMuted,
        )
    }
}

internal object BodyMetricWheelMath {
    fun indexForInt(values: List<Int>, initialValue: Int?, fallback: Int): Int {
        if (values.isEmpty()) return 0
        val target = initialValue ?: fallback
        val exact = values.indexOf(target)
        if (exact >= 0) return exact
        return values.indices.minByOrNull { abs(values[it] - target) } ?: 0
    }

    fun splitDecimal(
        initialValue: Double?,
        fallback: Double,
        validRange: ClosedFloatingPointRange<Double>,
    ): Pair<Int, Int> {
        val minTenths = (validRange.start * 10.0).roundToInt()
        val maxTenths = (validRange.endInclusive * 10.0).roundToInt()
        val raw = (initialValue ?: fallback).coerceIn(validRange.start, validRange.endInclusive)
        val tenths = (raw * 10.0).roundToInt().coerceIn(minTenths, maxTenths)
        return (tenths / 10) to (tenths % 10)
    }

    fun combineDecimal(
        whole: Int,
        tenth: Int,
        validRange: ClosedFloatingPointRange<Double>,
    ): Double {
        val minTenths = (validRange.start * 10.0).roundToInt()
        val maxTenths = (validRange.endInclusive * 10.0).roundToInt()
        val combinedTenths = (whole * 10 + tenth).coerceIn(minTenths, maxTenths)
        return combinedTenths / 10.0
    }
}

private val ConsumeVerticalOverscroll = object : NestedScrollConnection {
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
        Offset(0f, available.y)

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity =
        Velocity(0f, available.y)
}

/**
 * iOS-style vertical wheel picker with a fixed center selection box, snap fling, subtle
 * 3D drum perspective/fade, tap-to-center, and haptic ticks.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun <T> WheelPickerColumn(
    items: List<T>,
    selectedIndex: Int,
    onSelectedIndexChange: (Int) -> Unit,
    label: (T) -> String,
    modifier: Modifier = Modifier,
    itemHeight: Dp = 46.dp,
    visibleCount: Int = 5,
    textAlign: TextAlign = TextAlign.Center,
) {
    val halfVisible = visibleCount / 2
    val safeIndex = selectedIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = safeIndex)
    val flingBehavior = rememberSnapFlingBehavior(lazyListState = listState)
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current

    val centeredIndex by remember(items.size) {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val visibleItems = layoutInfo.visibleItemsInfo
            if (visibleItems.isEmpty()) {
                safeIndex
            } else {
                val viewportCenter = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2f
                visibleItems
                    .minByOrNull { abs((it.offset + it.size / 2f) - viewportCenter) }
                    ?.index
                    ?.coerceIn(0, (items.size - 1).coerceAtLeast(0))
                    ?: safeIndex
            }
        }
    }

    var hapticReady by remember { mutableStateOf(false) }
    var lastReported by remember { mutableIntStateOf(safeIndex) }
    LaunchedEffect(centeredIndex) {
        if (hapticReady && centeredIndex != lastReported) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
        hapticReady = true
        lastReported = centeredIndex
        onSelectedIndexChange(centeredIndex)
    }

    LaunchedEffect(safeIndex, listState.isScrollInProgress) {
        if (!listState.isScrollInProgress && centeredIndex != safeIndex) {
            listState.animateScrollToItem(safeIndex)
        }
    }

    LazyColumn(
        state = listState,
        flingBehavior = flingBehavior,
        contentPadding = PaddingValues(vertical = itemHeight * halfVisible),
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .fillMaxHeight()
            .nestedScroll(ConsumeVerticalOverscroll),
    ) {
        itemsIndexed(items) { index, value ->
            val offsetRatio by remember {
                derivedStateOf {
                    val layoutInfo = listState.layoutInfo
                    val info = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
                    if (info == null || info.size == 0) {
                        (index - centeredIndex).toFloat()
                    } else {
                        val viewportCenter = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2f
                        val itemCenter = info.offset + info.size / 2f
                        (itemCenter - viewportCenter) / info.size.toFloat()
                    }
                }
            }
            val isCentered = index == centeredIndex
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(itemHeight)
                    .graphicsLayer {
                        val dist = abs(offsetRatio).coerceIn(0f, 2.5f)
                        alpha = (1f - dist * 0.32f).coerceIn(0.22f, 1f)
                        val s = (1f - dist * 0.11f).coerceIn(0.76f, 1f)
                        scaleX = s
                        scaleY = s
                        rotationX = (-offsetRatio * 18f).coerceIn(-45f, 45f)
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        scope.launch { listState.animateScrollToItem(index) }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label(value),
                    fontSize = if (isCentered) 20.sp else 17.sp,
                    fontWeight = if (isCentered) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (isCentered) PulseColors.textPrimary else PulseColors.textSecondary,
                    textAlign = textAlign,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun WheelPickerContainer(
    itemHeight: Dp = 46.dp,
    visibleCount: Int = 5,
    content: @Composable BoxScope.() -> Unit,
) {
    val wheelHeight = itemHeight * visibleCount
    val fadeHeight = itemHeight * 1.35f
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .height(wheelHeight),
    ) {
        // Fixed iOS-style center selection highlight box
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(itemHeight)
                .align(Alignment.Center)
                .clip(RoundedCornerShape(12.dp))
                .background(PulseColors.accentSoft)
                .border(1.dp, PulseColors.accent.copy(alpha = 0.35f), RoundedCornerShape(12.dp)),
        )

        content()

        // Top & bottom edge fade masks so numbers scroll smoothly into the frame
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(fadeHeight)
                .align(Alignment.TopCenter)
                .background(
                    Brush.verticalGradient(
                        listOf(PulseColors.secondaryBackground, Color.Transparent),
                    ),
                ),
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(fadeHeight)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, PulseColors.secondaryBackground),
                    ),
                ),
        )
    }
}

/** Bottom-sheet iOS-style wheel picker with Clear + Done (iOS `IntegerPickerSheet`). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NumberPickerSheet(
    title: String,
    values: List<Int>,
    initialValue: Int?,
    fallback: Int,
    label: (Int) -> String,
    onSave: (Int?) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedIndex by remember(values, initialValue, fallback) {
        mutableIntStateOf(BodyMetricWheelMath.indexForInt(values, initialValue, fallback))
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = PulseColors.secondaryBackground,
    ) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = {
                    onSave(null)
                    onDismiss()
                }) { Text(stringResource(R.string.action_clear), color = PulseColors.textSecondary) }
                Spacer(Modifier.weight(1f))
                Text(
                    title,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = PulseColors.textPrimary,
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = {
                    onSave(values.getOrNull(selectedIndex))
                    onDismiss()
                }) { Text(stringResource(R.string.action_done), color = PulseColors.accent, fontWeight = FontWeight.SemiBold) }
            }
            Spacer(Modifier.height(4.dp))
            WheelPickerContainer {
                WheelPickerColumn(
                    items = values,
                    selectedIndex = selectedIndex,
                    onSelectedIndexChange = { selectedIndex = it },
                    label = label,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

/**
 * Bottom-sheet two-column iOS-style wheel picker for decimal weight (whole + `.0..9` + unit).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WeightWheelPickerSheet(
    title: String,
    initialValue: Double?,
    fallback: Double,
    unit: String,
    validRange: ClosedFloatingPointRange<Double>,
    onSave: (Double?) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val minWhole = validRange.start.toInt()
    val maxWhole = validRange.endInclusive.toInt()
    val wholeValues = remember(minWhole, maxWhole) { (minWhole..maxWhole).toList() }
    val tenthValues = remember { (0..9).toList() }

    val (initWhole, initTenth) = remember(initialValue, fallback, validRange) {
        BodyMetricWheelMath.splitDecimal(initialValue, fallback, validRange)
    }
    var selectedWholeIndex by remember(wholeValues, initWhole) {
        mutableIntStateOf(BodyMetricWheelMath.indexForInt(wholeValues, initWhole, fallback.toInt()))
    }
    var selectedTenthIndex by remember(initTenth) {
        mutableIntStateOf(initTenth.coerceIn(0, 9))
    }

    val currentWhole = wholeValues.getOrElse(selectedWholeIndex) { initWhole }
    val currentTenth = tenthValues.getOrElse(selectedTenthIndex) { initTenth }
    val decimalSep = remember {
        java.text.DecimalFormatSymbols.getInstance().decimalSeparator.toString()
    }

    LaunchedEffect(currentWhole, selectedTenthIndex, maxWhole) {
        val maxEndTenths = ((validRange.endInclusive - maxWhole) * 10.0).roundToInt().coerceIn(0, 9)
        if (currentWhole == maxWhole && selectedTenthIndex > maxEndTenths) {
            selectedTenthIndex = maxEndTenths
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = PulseColors.secondaryBackground,
    ) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = {
                    onSave(null)
                    onDismiss()
                }) { Text(stringResource(R.string.action_clear), color = PulseColors.textSecondary) }
                Spacer(Modifier.weight(1f))
                Text(
                    title,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = PulseColors.textPrimary,
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = {
                    onSave(BodyMetricWheelMath.combineDecimal(currentWhole, currentTenth, validRange))
                    onDismiss()
                }) {
                    Text(
                        stringResource(R.string.action_done),
                        color = PulseColors.accent,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            WheelPickerContainer {
                Row(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Spacer(Modifier.weight(0.5f))
                    WheelPickerColumn(
                        items = wholeValues,
                        selectedIndex = selectedWholeIndex,
                        onSelectedIndexChange = { selectedWholeIndex = it },
                        label = { it.toString() },
                        modifier = Modifier.weight(1.2f),
                    )
                    Text(
                        text = decimalSep,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = PulseColors.textPrimary,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                    WheelPickerColumn(
                        items = tenthValues,
                        selectedIndex = selectedTenthIndex,
                        onSelectedIndexChange = { selectedTenthIndex = it },
                        label = { it.toString() },
                        modifier = Modifier.weight(0.8f),
                    )
                    Text(
                        text = unit,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                        color = PulseColors.textSecondary,
                        modifier = Modifier.padding(start = 8.dp, end = 8.dp),
                    )
                    Spacer(Modifier.weight(0.4f))
                }
            }
        }
    }
}

// MARK: - GoalEditor

@Composable
fun GoalEditor(
    draft: GoalDraft,
    onDraftChange: (GoalDraft) -> Unit,
    units: UnitSystem,
    modifier: Modifier = Modifier,
    includeWeeklyWorkouts: Boolean = true,
) {
    val distanceUnit = if (units == UnitSystem.METRIC) stringResource(R.string.unit_km) else stringResource(R.string.unit_mi)
    val distanceRange = if (units == UnitSystem.METRIC) 1f..30f else 1f..20f

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        SectionHeaderCaps(stringResource(R.string.editor_daily_targets))
        GoalSliderCard(
            title = stringResource(R.string.metric_steps),
            icon = Icons.AutoMirrored.Filled.DirectionsWalk,
            tint = PulseColors.steps,
            value = draft.steps.toFloat(),
            range = 2_000f..20_000f,
            step = 500f,
            label = "%,d".format(draft.steps.toInt()),
            onValueChange = { onDraftChange(draft.copy(steps = it)) },
        )
        GoalSliderCard(
            title = stringResource(R.string.metric_distance),
            icon = Icons.Filled.Place,
            tint = PulseColors.distance,
            value = draft.distance.toFloat(),
            range = distanceRange,
            step = 0.5f,
            label = "%.1f %s".format(draft.distance, distanceUnit),
            onValueChange = { onDraftChange(draft.copy(distance = it)) },
        )
        GoalSliderCard(
            title = stringResource(R.string.metric_calories),
            icon = Icons.Filled.LocalFireDepartment,
            tint = PulseColors.calories,
            value = draft.calories.toFloat(),
            range = 100f..2_000f,
            step = 50f,
            label = stringResource(R.string.value_cal, draft.calories.toInt()),
            onValueChange = { onDraftChange(draft.copy(calories = it)) },
        )
        GoalSliderCard(
            title = stringResource(R.string.goal_active_minutes),
            icon = Icons.Filled.Timer,
            tint = PulseColors.readiness,
            value = draft.activeMinutes.toFloat(),
            range = 10f..180f,
            step = 5f,
            label = stringResource(R.string.value_min, draft.activeMinutes.toInt()),
            onValueChange = { onDraftChange(draft.copy(activeMinutes = it)) },
        )
        GoalSliderCard(
            title = stringResource(R.string.metric_sleep),
            icon = Icons.Filled.Bedtime,
            tint = PulseColors.sleep,
            value = draft.sleepHours.toFloat(),
            range = 5f..10f,
            step = 0.5f,
            label = stringResource(R.string.value_hours_decimal, "%.1f".format(draft.sleepHours)),
            onValueChange = { onDraftChange(draft.copy(sleepHours = it)) },
        )

        if (includeWeeklyWorkouts) {
            SectionHeaderCaps(stringResource(R.string.editor_weekly_target))
            GoalSliderCard(
                title = stringResource(R.string.metric_workouts),
                icon = Icons.Filled.DirectionsRun,
                tint = PulseColors.success,
                value = draft.workouts.toFloat(),
                range = 1f..7f,
                step = 1f,
                label = stringResource(R.string.value_per_week, draft.workouts.toInt()),
                onValueChange = { onDraftChange(draft.copy(workouts = it)) },
            )
        }
    }
}

@Composable
private fun GoalSliderCard(
    title: String,
    icon: ImageVector,
    tint: Color,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    step: Float,
    label: String,
    onValueChange: (Double) -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(PulseColors.card)
            .border(1.dp, PulseColors.borderSubtle, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(tint.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, Modifier.size(16.dp), tint = tint)
            }
            Text(
                title,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = PulseColors.textPrimary,
            )
            Spacer(Modifier.weight(1f))
            Text(
                label,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                color = tint,
            )
        }
        Slider(
            value = value,
            onValueChange = { raw ->
                // Snap to the step grid so values match the iOS stepped sliders.
                val snapped = (((raw - range.start) / step).roundToInt() * step + range.start)
                    .coerceIn(range.start, range.endInclusive)
                onValueChange(snapped.toDouble())
            },
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = tint,
                activeTrackColor = tint,
                inactiveTrackColor = PulseColors.elevated,
            ),
        )
    }
}
