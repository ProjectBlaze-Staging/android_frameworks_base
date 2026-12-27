/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.statusbar.quickactions.popups.ui.compose

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.android.systemui.common.shared.model.Icon
import com.android.systemui.penguin.CosFeature
import com.android.systemui.penguin.rememberCosFeature
import com.android.systemui.statusbar.quickactions.popups.shared.DynamicIslandFeatureSettings
import com.android.systemui.statusbar.quickactions.popups.ui.model.ChipIcon
import com.android.systemui.statusbar.quickactions.popups.ui.model.ColorsModel
import com.android.systemui.statusbar.quickactions.popups.ui.model.PopupChipId
import com.android.systemui.statusbar.quickactions.popups.ui.model.PopupChipModel
import com.android.systemui.statusbar.quickactions.popups.ui.model.PopupContentModel
import com.android.systemui.statusbar.quickactions.popups.ui.model.SystemEventKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Number of concurrently active tasks at which the island starts showing an icon-only companion
 * "peek" chip beside the main one (ported from SmartIsland's secondary bubble). Matches SmartIsland,
 * which reveals its secondary bubble as soon as a second task exists (e.g. Media + Flashlight); the
 * companion then stands in for the two swipe-hint dots.
 */
private const val COMPANION_MIN_TASKS = 2

/** Phone-only centered dynamic island that pages through active popup chips. */
@Composable
fun StatusBarDynamicIslandContainer(
    chips: List<PopupChipModel.Shown>,
    onMediaControlPopupVisibilityChanged: (Boolean) -> Unit,
    onIslandBoundsChanged: (android.graphics.Rect) -> Unit = {},
    appHandleBounds: List<android.graphics.Rect> = emptyList(),
    modifier: Modifier = Modifier,
) {
    val cutoutSpec = rememberDynamicIslandCutoutSpec()
    val context = LocalContext.current
    val manualOffsetX by
        remember { DynamicIslandFeatureSettings.observeDynamicIslandOffsetX(context) }
            .collectAsState(initial = 0)
    val manualOffsetY by
        remember { DynamicIslandFeatureSettings.observeDynamicIslandOffsetY(context) }
            .collectAsState(initial = 0)
    val manualScale by
        remember { DynamicIslandFeatureSettings.observeDynamicIslandManualScale(context) }
            .collectAsState(initial = 1f)
    val previewEnabled by
        remember { DynamicIslandFeatureSettings.observeDynamicIslandPreview(context) }
            .collectAsState(initial = false)

    val effectiveChips = remember(chips, previewEnabled) {
        if (chips.isEmpty() && previewEnabled) {
            listOf(
                PopupChipModel.Shown(
                    chipId = PopupChipId.MediaControl,
                    icons = listOf(
                        ChipIcon(
                            icon = Icon.Resource(com.android.systemui.res.R.drawable.ic_music_note, null),
                            tint = true,
                        )
                    ),
                    chipText = "Dynamic Island",
                    colors = ColorsModel.SystemTheme,
                    isPopupShown = false,
                    contentDescription = "Dynamic Island Preview",
                    popupContent = PopupContentModel.None,
                )
            )
        } else {
            chips
        }
    }
    val chips = effectiveChips
    // Tablets show the desktop-windowing app handle at the top centre, where the island sits.
    // Step the island aside so the handle stays visible and tappable. Phones keep their layout.
    val avoidAppHandles = dynamicIslandAvoidsAppHandles()
    var islandBounds by remember { mutableStateOf(Rect.Zero) }
    val appHandleGapPx = with(LocalDensity.current) { DynamicIslandCompanionGap.toPx() }
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val appHandleShift by
        animateFloatAsState(
            targetValue =
                if (avoidAppHandles) {
                    appHandleClearance(islandBounds, appHandleBounds, appHandleGapPx, isRtl)
                } else {
                    0f
                },
            animationSpec = tween(300, easing = FastOutSlowInEasing),
            label = "islandAppHandleShift",
        )
    val (_, heightScale) = rememberDynamicIslandSizeScale()
    val cos = rememberCosFeature(CosFeature.Island)
    var selectedChipId by remember { mutableStateOf<PopupChipId?>(null) }
    var popupAnchorChip by remember { mutableStateOf<PopupChipModel.Shown?>(null) }
    var popupVisible by remember { mutableStateOf(false) }
    var knownChipIds by remember { mutableStateOf<List<PopupChipId>>(emptyList()) }
    var mainChipBounds by remember { mutableStateOf<Rect?>(null) }
    var companionChipBounds by remember { mutableStateOf<Rect?>(null) }
    var popupOriginBounds by remember { mutableStateOf<Rect?>(null) }
    var lastDirection by remember { mutableIntStateOf(1) }

    LaunchedEffect(chips) {
        val currentChipIds = chips.map { it.chipId }
        val newestChipId =
            if (knownChipIds.isEmpty()) {
                null
            } else {
                currentChipIds.lastOrNull { it !in knownChipIds }
            }
        selectedChipId =
            when {
                newestChipId != null -> newestChipId
                chips.any { it.chipId == selectedChipId } -> selectedChipId
                else -> chips.firstOrNull()?.chipId
            }
        knownChipIds = currentChipIds
    }

    val selectedIndex = chips.indexOfFirst { it.chipId == selectedChipId }.coerceAtLeast(0)
    val selectedChip = chips.getOrNull(selectedIndex)
    val shownChip = chips.firstOrNull { it.isPopupShown }

    LaunchedEffect(shownChip) {
        if (shownChip != null) {
            if (popupAnchorChip == null) {
                val fromPeek = shownChip.chipId != selectedChipId
                popupOriginBounds =
                    if (fromPeek && companionChipBounds != null) companionChipBounds else mainChipBounds
            }
            popupAnchorChip = shownChip
            popupVisible = true
        } else if (popupAnchorChip != null) {
            popupVisible = false
            delay(220)
            popupAnchorChip = null
        }
    }

    LaunchedEffect(chips) {
        onMediaControlPopupVisibilityChanged(
            chips.any { it.chipId == PopupChipId.MediaControl && it.isPopupShown }
        )
    }

    val switchScaleAnim = remember { Animatable(1f) }
    var switchInitialized by remember { mutableStateOf(false) }
    LaunchedEffect(selectedChipId) {
        if (!switchInitialized) {
            switchInitialized = true
            return@LaunchedEffect
        }
        switchScaleAnim.animateTo(0.92f, tween(40, easing = FastOutSlowInEasing))
        switchScaleAnim.animateTo(
            1f,
            spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = 650f),
        )
    }

    var swallowSeq by remember {
        mutableIntStateOf(
            runCatching {
                Settings.Global.getInt(context.contentResolver, "blaze_island_swallow_seq", 0)
            }.getOrDefault(0)
        )
    }
    var initialSwallowSeq by remember { mutableIntStateOf(swallowSeq) }
    DisposableEffect(context) {
        val resolver = context.contentResolver
        val uri = Settings.Global.getUriFor("blaze_island_swallow_seq")
        val observer =
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    swallowSeq =
                        runCatching {
                            Settings.Global.getInt(resolver, "blaze_island_swallow_seq", 0)
                        }.getOrDefault(0)
                }
            }
        if (uri != null) {
            resolver.registerContentObserver(uri, false, observer)
        }
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    LaunchedEffect(swallowSeq) {
        if (swallowSeq != initialSwallowSeq) {
            initialSwallowSeq = swallowSeq
            val callChip = chips.firstOrNull {
                (it.popupContent as? PopupContentModel.SystemEvent)?.kind == SystemEventKind.Call
            }
            if (callChip != null) {
                selectedChipId = callChip.chipId
            } else if (chips.any { it.chipId == PopupChipId.MediaControl }) {
                selectedChipId = PopupChipId.MediaControl
            }
            if (!cos) {
                switchScaleAnim.animateTo(0.90f, tween(60, easing = FastOutSlowInEasing))
                switchScaleAnim.animateTo(1.18f, tween(180, easing = FastOutSlowInEasing))
                switchScaleAnim.animateTo(
                    1f,
                    spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = 520f),
                )
            }
        }
    }

    fun selectRelative(direction: Int) {
        if (chips.size <= 1) return
        lastDirection = if (direction >= 0) 1 else -1
        val newIndex = (selectedIndex + direction).mod(chips.size)
        val newChip = chips[newIndex]
        selectedChipId = newChip.chipId
        if (popupVisible) {
            newChip.showPopup()
        }
    }

    val showCompanion = chips.size >= COMPANION_MIN_TASKS
    val companionOnRight = lastDirection >= 0
    val companionChip =
        if (showCompanion) {
            chips.getOrNull((selectedIndex + lastDirection).mod(chips.size))
        } else {
            null
        }
    var naturalCenterX by remember { mutableFloatStateOf(Float.NaN) }
    val companionDiameter = DynamicIslandCompanionDiameter * heightScale
    val companionBalance = companionDiameter + DynamicIslandCompanionGap
    val effectivePageCount = if (showCompanion) 1 else chips.size
    val hostView = LocalView.current

    SideEffect {
        val targetView = (hostView.parent as? android.view.View) ?: hostView
        targetView.translationX = manualOffsetX.toFloat()
        targetView.translationY = manualOffsetY.toFloat()
        targetView.scaleX = manualScale
        targetView.scaleY = manualScale
        var p: android.view.View? = hostView
        while (p != null) {
            if (p is android.view.ViewGroup) {
                p.clipChildren = false
                p.clipToPadding = false
            }
            p.clipToOutline = false
            p = p.parent as? android.view.View
        }
    }

    Box(
        modifier =
            modifier
                .padding(horizontal = 8.dp)
                .then(
                    if (cutoutSpec.cutoutCenterX != null) {
                        Modifier.onPlaced { naturalCenterX = it.boundsInWindow().center.x }
                            .graphicsLayer {
                                val natural = naturalCenterX
                                translationX =
                                    if (natural.isNaN() || natural == 0f) 0f
                                    else cutoutSpec.cutoutCenterX - natural
                            }
                    } else {
                        val center =
                            LocalView.current.rootView.width.takeIf { it > 0 }?.div(2f)
                                ?: (LocalView.current.resources.displayMetrics.widthPixels / 2f)
                        Modifier.onPlaced { naturalCenterX = it.boundsInWindow().center.x }
                            .graphicsLayer {
                                val natural = naturalCenterX
                                translationX =
                                    if (natural.isNaN() || natural == 0f) 0f
                                    else center - natural
                            }
                    }
                )
                .then(
                    if (avoidAppHandles) {
                        Modifier.onPlaced { islandBounds = it.boundsInWindow() }
                            .graphicsLayer { translationX = appHandleShift }
                    } else {
                        Modifier
                    }
                )
                .onGloballyPositioned { coordinates ->
                    val b = coordinates.boundsInWindow()
                    onIslandBoundsChanged(
                        if (chips.isEmpty()) {
                            android.graphics.Rect()
                        } else {
                            val cx = (b.left + b.right) * 0.5f
                            val cy = (b.top + b.bottom) * 0.5f
                            val halfW = b.width * 0.5f * manualScale
                            val halfH = b.height * 0.5f * manualScale
                            android.graphics.Rect(
                                (cx - halfW + manualOffsetX).toInt(),
                                (cy - halfH + manualOffsetY).toInt(),
                                (cx + halfW + manualOffsetX).toInt(),
                                (cy + halfH + manualOffsetY).toInt(),
                            )
                        }
                    )
                },
        contentAlignment = Alignment.Center,
    ) {
        if (cos) {
            val leaving = remember { arrayOfNulls<PopupChipModel.Shown>(1) }
            var present by remember { mutableStateOf(false) }
            if (selectedChip != null) {
                leaving[0] = selectedChip
                SideEffect { present = true }
            }
            val chip = selectedChip ?: leaving[0]
            if (chip != null && (selectedChip != null || present)) {
                val slopPx = with(LocalDensity.current) { 30.dp.toPx() }
                var dragged by remember { mutableFloatStateOf(0f) }
                val collapseState = rememberDynamicIslandCollapseState(chip.isPopupShown)
                CosIslandShell(
                    key = chip.chipId,
                    visible = selectedChip != null,
                    hole = cutoutSpec.holeSize,
                    moons = false,
                    onGone = {
                        present = false
                        leaving[0] = null
                    },
                    modifier =
                        Modifier.graphicsLayer {
                                scaleX = collapseState.scaleX
                                scaleY = collapseState.scaleY
                                alpha = collapseState.contentAlpha
                            }
                            .pointerInput(chips.size) {
                            detectHorizontalDragGestures(
                                onDragStart = { dragged = 0f },
                                onDragEnd = {
                                    when {
                                        dragged <= -slopPx -> selectRelative(1)
                                        dragged >= slopPx -> selectRelative(-1)
                                    }
                                    dragged = 0f
                                },
                                onHorizontalDrag = { change, amount ->
                                    dragged += amount
                                    if (chips.size > 1) change.consume()
                                },
                            )
                        },
                ) {
                    StatusBarDynamicIslandChip(
                        viewModel = chip,
                        pageCount = 1,
                        cutoutSpec = cutoutSpec,
                        onChipBoundsChanged = { bounds -> mainChipBounds = bounds },
                        onTap = { if (chip.isPopupShown) chip.hidePopup() else chip.showPopup() },
                        cos = true,
                    )
                }
            }
        } else if (selectedChip != null) Row(
            modifier =
                Modifier.graphicsLayer {
                    scaleX = switchScaleAnim.value
                    scaleY = switchScaleAnim.value
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showCompanion && companionChip != null) {
                if (companionOnRight) {
                    Spacer(modifier = Modifier.width(companionBalance))
                } else {
                    CompanionChip(
                        viewModel = companionChip,
                        diameter = companionDiameter,
                        onTap = { companionChip.showPopup() },
                        onBoundsChanged = { companionChipBounds = it },
                    )
                    Spacer(modifier = Modifier.width(DynamicIslandCompanionGap))
                }
            }

            AnimatedContent(
                targetState = selectedChip.chipId,
                transitionSpec = {
                    if (targetState == initialState) {
                        fadeIn(animationSpec = tween(150)) togetherWith
                            fadeOut(animationSpec = tween(150))
                    } else {
                        val slideDirection =
                            if (
                                chips.indexOfFirst { it.chipId == targetState } >
                                    chips.indexOfFirst { it.chipId == initialState }
                            ) {
                                1
                            } else {
                                -1
                            }
                        (slideInHorizontally(
                            animationSpec = tween(220),
                            initialOffsetX = { fullWidth -> slideDirection * fullWidth / 2 },
                        ) + fadeIn(animationSpec = tween(180))) togetherWith
                            (slideOutHorizontally(
                                animationSpec = tween(200),
                                targetOffsetX = { fullWidth -> -slideDirection * fullWidth / 3 },
                            ) + fadeOut(animationSpec = tween(140)))
                    }
                },
                label = "dynamic_island_chip",
            ) { chipId ->
                val chip = chips.firstOrNull { it.chipId == chipId } ?: return@AnimatedContent
                var dragAccumulator by remember(chipId, chips.size) { mutableFloatStateOf(0f) }
                val dragOffset = remember(chipId, chips.size) { Animatable(0f) }
                val thresholdPx = with(LocalDensity.current) { 36.dp.toPx() }
                val maxFollowPx = with(LocalDensity.current) { 40.dp.toPx() }
                val dragScope = rememberCoroutineScope()

                StatusBarDynamicIslandChip(
                    viewModel = chip,
                    pageCount = effectivePageCount,
                    cutoutSpec = cutoutSpec,
                    onChipBoundsChanged = { bounds -> mainChipBounds = bounds },
                    modifier =
                        Modifier.graphicsLayer { translationX = dragOffset.value }
                            .pointerInput(chips.size, chip.chipId) {
                                detectHorizontalDragGestures(
                                    onDragEnd = {
                                        val switched =
                                            when {
                                                dragAccumulator <= -thresholdPx -> {
                                                    selectRelative(1)
                                                    true
                                                }
                                                dragAccumulator >= thresholdPx -> {
                                                    selectRelative(-1)
                                                    true
                                                }
                                                else -> false
                                            }
                                        dragAccumulator = 0f
                                        dragScope.launch {
                                            if (switched) {
                                                dragOffset.snapTo(0f)
                                            } else {
                                                dragOffset.animateTo(
                                                    targetValue = 0f,
                                                    animationSpec =
                                                        spring(
                                                            dampingRatio =
                                                                Spring.DampingRatioMediumBouncy,
                                                            stiffness = Spring.StiffnessMedium,
                                                        ),
                                                )
                                            }
                                        }
                                    },
                                    onDragCancel = {
                                        dragAccumulator = 0f
                                        dragScope.launch {
                                            dragOffset.animateTo(
                                                targetValue = 0f,
                                                animationSpec =
                                                    spring(
                                                        dampingRatio =
                                                            Spring.DampingRatioMediumBouncy,
                                                        stiffness = Spring.StiffnessMedium,
                                                    ),
                                            )
                                        }
                                    },
                                    onHorizontalDrag = { change, dragAmount ->
                                        dragAccumulator += dragAmount
                                        val target =
                                            (dragAccumulator * 0.5f)
                                                .coerceIn(-maxFollowPx, maxFollowPx)
                                        dragScope.launch { dragOffset.snapTo(target) }
                                        if (chips.size > 1 && abs(dragAccumulator) > 8f) {
                                            change.consume()
                                        }
                                    },
                                )
                            },
                    onTap = {
                        if (chip.isPopupShown) chip.hidePopup() else chip.showPopup()
                    },
                )
            }

            if (showCompanion && companionChip != null) {
                if (companionOnRight) {
                    Spacer(modifier = Modifier.width(DynamicIslandCompanionGap))
                    CompanionChip(
                        viewModel = companionChip,
                        diameter = companionDiameter,
                        onTap = { companionChip.showPopup() },
                        onBoundsChanged = { companionChipBounds = it },
                    )
                } else {
                    Spacer(modifier = Modifier.width(companionBalance))
                }
            }
        }

        popupAnchorChip?.let { anchoredChip ->
            StatusBarPopup(
                viewModel = shownChip ?: anchoredChip,
                isVisible = popupVisible,
                chipBoundsInScreen = popupOriginBounds,
                canPage = chips.size > 1,
                pageDirection = lastDirection,
                onPage = { direction -> selectRelative(direction) },
                cos = cos,
            )
        }
    }
}

private const val TABLET_MIN_WIDTH_DP = 600

/** Whether the island steps aside for app handles: tablets only, phones keep their layout. */
@Composable
internal fun dynamicIslandAvoidsAppHandles(): Boolean =
    LocalConfiguration.current.smallestScreenWidthDp >= TABLET_MIN_WIDTH_DP

/**
 * How far to move an island at [island] so it clears every app handle it overlaps, stepping
 * towards the end side and leaving [gapPx] between them. Zero when nothing overlaps.
 */
private fun appHandleClearance(
    island: Rect,
    appHandles: List<android.graphics.Rect>,
    gapPx: Float,
    isRtl: Boolean,
): Float {
    if (island.width <= 0f) return 0f
    var left = island.left
    repeat(appHandles.size) {
        val hit =
            appHandles.firstOrNull {
                !it.isEmpty &&
                    it.left < left + island.width &&
                    it.right > left &&
                    it.top < island.bottom &&
                    it.bottom > island.top
            } ?: return left - island.left
        left = if (isRtl) hit.left - gapPx - island.width else hit.right + gapPx
    }
    return left - island.left
}
