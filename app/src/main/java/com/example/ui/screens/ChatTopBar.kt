package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.local.BotEntity
import com.example.ui.animation.CosmicFloatingDeltaPop
import com.example.ui.animation.CosmicVoiceEqualizer
import com.example.ui.animation.LocalCosmicMotionPolicy
import com.example.ui.components.BotAvatarImage
import com.example.ui.components.MorCamChipPill
import com.example.ui.components.MorCamCircleIconButton
import com.example.ui.components.MorCamGlassTextField
import com.example.ui.components.MorCamTokens
import com.example.ui.theme.DisplaySerifFontFamily
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.LiterarySerifFontFamily
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.round

private val TopBarPillShape = RoundedCornerShape(50)
private val HeaderInitialTextStyle = TextStyle(
    brush = Brush.verticalGradient(
        colors = listOf(Color.White, Color(0xFFF3E8FF), Color(0xFFD8B4FE))
    ),
    shadow = Shadow(
        color = Color(0xCCA855F7),
        offset = Offset(0f, 0f),
        blurRadius = 10f
    )
)
private val HeaderTitleTextStyle = TextStyle(
    shadow = Shadow(
        color = Color(0xCC120524),
        offset = Offset(0f, 1.5f),
        blurRadius = 6f
    )
)
private val StarredPillBgBrush = Brush.horizontalGradient(
    listOf(Color(0x883B1470), Color(0x99240C4A))
)
private val StarredPillBorderBrush = Brush.linearGradient(
    listOf(Color(0xFFFDE68A), Color(0xFFA855F7))
)
private val SpeakingBannerBgBrush = Brush.horizontalGradient(
    listOf(Color(0xA6200D44), Color(0xB814082C), Color(0xA6200D44))
)

internal fun formatSearchMatchCounter(activeMatchIndex: Int, matchCount: Int): String =
    if (matchCount > 0) {
        "${(activeMatchIndex + 1).coerceIn(1, matchCount)} / $matchCount eşleşme"
    } else {
        "Eşleşme bulunamadı"
    }

/**
 * Modular 1:1 Mor Cam Chat Top Bar combining the translucent glass header plate,
 * sigil/avatar medallion with floating affection delta pop, 4 aligned touch targets,
 * live Search Bar + Yıldızlı pill, and isolated TTS status banner.
 */
@Composable
internal fun ChatHeaderTopBar(
    bot: BotEntity,
    headerTitle: String,
    avatarInitial: String,
    emotionAuraColor: Color,
    pulseGlowAlpha: Float,
    affectionDeltaTrigger: Int,
    affectionDeltaText: String?,
    affectionDeltaPositive: Boolean,
    refGlassBitmaps: AetheriaRefGlassBitmaps,
    showSearchBar: Boolean,
    localSearchQuery: String,
    matchCount: Int,
    activeMatchIndex: Int,
    starredCount: Int,
    speakingMessageIdFlow: StateFlow<String?>,
    isImeVisible: Boolean,
    rootSize: IntSize,
    blurredBgBitmap: ImageBitmap,
    onBackClick: () -> Unit,
    onQuickProfileClick: () -> Unit,
    onToggleSearch: () -> Unit,
    onSettingsClick: () -> Unit,
    onQueryChange: (String) -> Unit,
    onClearQuery: () -> Unit,
    onPrevMatch: () -> Unit,
    onNextMatch: () -> Unit,
    onOpenStarredSheet: () -> Unit,
    onStopSpeaking: () -> Unit,
    branchFamilyCount: Int = 1,
    onOpenBranchTree: (() -> Unit)? = null,
    tokenMetrics: com.example.ui.viewmodel.TokenContextMetrics = com.example.ui.viewmodel.TokenContextMetrics(),
    activeGuestCount: Int = 0,
    onOpenGuestPicker: (() -> Unit)? = null,
    onOpenMemoryTimeline: (() -> Unit)? = null
) {
    val quick = LocalCosmicMotionPolicy.current.shouldUseQuickTransitions
    val safePulse = if (pulseGlowAlpha.isFinite()) pulseGlowAlpha.coerceIn(0f, 1f) else 0.5f
    val isTokenCounterEnabled by com.example.util.AppFeatureFlags.tokenCounter.collectAsStateWithLifecycle()
    val isMultiBotSceneEnabled by com.example.util.AppFeatureFlags.multiBotScene.collectAsStateWithLifecycle()
    val isMemoryTimelineEnabled by com.example.util.AppFeatureFlags.memoryTimeline.collectAsStateWithLifecycle()
    var showTokenBreakdownDialog by remember { mutableStateOf(false) }

    Box(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(top = 4.dp, bottom = 6.dp)
                .animateContentSize(animationSpec = tween(if (quick) 90 else 220, easing = FastOutSlowInEasing)),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(841f / 136f)
            ) {
                val headerW = maxWidth
                val headerH = maxHeight

                Canvas(modifier = Modifier.fillMaxSize()) {
                    if (refGlassBitmaps.headerNoLetter.width > 1) {
                        drawImage(
                            image = refGlassBitmaps.headerNoLetter,
                            dstOffset = IntOffset.Zero,
                            dstSize = IntSize(
                                round(size.width).toInt().coerceAtLeast(1),
                                round(size.height).toInt().coerceAtLeast(1)
                            ),
                            filterQuality = FilterQuality.High
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .offset(
                            x = headerW * (145f / 841f),
                            y = headerH * (30f / 136f)
                        )
                        .size(
                            width = headerW * (72f / 841f),
                            height = headerH * (76f / 136f)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    val fallbackInitial: @Composable () -> Unit = {
                        Text(
                            text = avatarInitial,
                            fontSize = 23.sp,
                            fontFamily = DisplaySerifFontFamily,
                            fontWeight = FontWeight.Normal,
                            style = HeaderInitialTextStyle
                        )
                    }
                    val builtInAvatarRes = remember(bot.id, bot.aiName, bot.universeName, bot.scenario) {
                        resolveBuiltInBotAvatarRes(bot)
                    }
                    if (bot.avatarUrl.isNotBlank()) {
                        BotAvatarImage(
                            avatarUrl = bot.avatarUrl,
                            contentDescription = headerTitle,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(headerW * (54f / 841f))
                                .clip(CircleShape)
                                .border(
                                    1.35.dp,
                                    emotionAuraColor.copy(alpha = (0.45f + 0.35f * safePulse).coerceIn(0f, 1f)),
                                    CircleShape
                                ),
                            fallback = fallbackInitial
                        )
                    } else if (builtInAvatarRes != null) {
                        androidx.compose.foundation.Image(
                            painter = androidx.compose.ui.res.painterResource(id = builtInAvatarRes),
                            contentDescription = headerTitle,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(headerW * (54f / 841f))
                                .clip(CircleShape)
                                .border(
                                    1.35.dp,
                                    emotionAuraColor.copy(alpha = (0.45f + 0.35f * safePulse).coerceIn(0f, 1f)),
                                    CircleShape
                                )
                        )
                    } else {
                        fallbackInitial()
                    }
                    if (affectionDeltaTrigger > 0) {
                        CosmicFloatingDeltaPop(
                            deltaText = affectionDeltaText,
                            triggerKey = affectionDeltaTrigger,
                            color = if (affectionDeltaPositive) Color(0xFF4ADE80) else Color(0xFFF472B6),
                            modifier = Modifier.align(Alignment.TopCenter)
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .offset(
                            x = headerW * (248f / 841f),
                            y = headerH * (24f / 136f)
                        )
                        .size(
                            width = headerW * (360f / 841f),
                            height = headerH * (46f / 136f)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = headerTitle,
                        color = Color(0xFFFBF8FF),
                        fontSize = if (headerTitle.length > 20) 14.5.sp else 15.5.sp,
                        fontWeight = FontWeight.Normal,
                        fontFamily = LiterarySerifFontFamily,
                        letterSpacing = 0.1.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        style = HeaderTitleTextStyle
                    )
                }

                Row(
                    modifier = Modifier.fillMaxSize(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .weight(0.145f)
                            .semantics {
                                contentDescription = "Geri dön"
                                role = Role.Button
                            }
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = onBackClick
                            )
                            .testTag("chat_header_back_button")
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .weight(0.595f)
                            .semantics {
                                contentDescription = "$headerTitle profili ve duygular"
                                role = Role.Button
                            }
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = onQuickProfileClick
                            )
                            .testTag("chat_header_quick_profile_button")
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .weight(0.125f)
                            .semantics {
                                contentDescription = "Sohbette ara"
                                role = Role.Button
                            }
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = onToggleSearch
                            )
                            .testTag("chat_search_toggle_button")
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .weight(0.135f)
                            .semantics {
                                contentDescription = "Karakter ayarları"
                                role = Role.Button
                            }
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = onSettingsClick
                            )
                            .testTag("bot_settings_button")
                    )
                }
            }

            ChatExperimentalStatusPillBar(
                branchFamilyCount = branchFamilyCount,
                onOpenBranchTree = onOpenBranchTree,
                isTokenCounterEnabled = isTokenCounterEnabled,
                tokenMetrics = tokenMetrics,
                onOpenTokenBreakdown = { showTokenBreakdownDialog = true },
                isMultiBotSceneEnabled = isMultiBotSceneEnabled,
                activeGuestCount = activeGuestCount,
                onOpenGuestPicker = onOpenGuestPicker,
                isMemoryTimelineEnabled = isMemoryTimelineEnabled,
                onOpenMemoryTimeline = onOpenMemoryTimeline
            )

            ChatSearchBarAndNavigation(
                visible = showSearchBar,
                localSearchQuery = localSearchQuery,
                matchCount = matchCount,
                activeMatchIndex = activeMatchIndex,
                starredCount = starredCount,
                rootSize = rootSize,
                blurredBgBitmap = blurredBgBitmap,
                onQueryChange = onQueryChange,
                onClearQuery = onClearQuery,
                onPrevMatch = onPrevMatch,
                onNextMatch = onNextMatch,
                onOpenStarredSheet = onOpenStarredSheet
            )

            ChatSpeakingStatusBanner(
                speakingMessageIdFlow = speakingMessageIdFlow,
                isImeVisible = isImeVisible,
                rootSize = rootSize,
                blurredBgBitmap = blurredBgBitmap,
                onStopSpeaking = onStopSpeaking
            )
        }
    }

    if (showTokenBreakdownDialog && isTokenCounterEnabled) {
        ChatTokenBreakdownDialog(
            bot = bot,
            metrics = tokenMetrics,
            onDismiss = { showTokenBreakdownDialog = false }
        )
    }
}

internal fun formatCompactTokens(tokens: Long): String {
    val safe = tokens.coerceAtLeast(0L)
    return when {
        safe >= 1_000_000L -> String.format(java.util.Locale.US, "%.1fM", safe / 1_000_000.0)
        safe >= 1_000L -> String.format(java.util.Locale.US, "%.1fK", safe / 1_000.0)
        else -> safe.toString()
    }
}

internal fun formatCompactTokens(tokens: Int): String = formatCompactTokens(tokens.toLong())

@Composable
private fun ChatExperimentalStatusPillBar(
    branchFamilyCount: Int,
    onOpenBranchTree: (() -> Unit)?,
    isTokenCounterEnabled: Boolean,
    tokenMetrics: com.example.ui.viewmodel.TokenContextMetrics,
    onOpenTokenBreakdown: () -> Unit,
    isMultiBotSceneEnabled: Boolean,
    activeGuestCount: Int,
    onOpenGuestPicker: (() -> Unit)?,
    isMemoryTimelineEnabled: Boolean,
    onOpenMemoryTimeline: (() -> Unit)?
) {
    val showBranches = branchFamilyCount > 1 && onOpenBranchTree != null
    val showMultiBot = isMultiBotSceneEnabled && onOpenGuestPicker != null
    val showTimeline = isMemoryTimelineEnabled && onOpenMemoryTimeline != null
    val showAny = showBranches || isTokenCounterEnabled || showMultiBot || showTimeline
    if (!showAny) return

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (showBranches) {
            Row(
                modifier = Modifier
                    .clip(TopBarPillShape)
                    .background(Color(0x99251046))
                    .border(BorderStroke(0.95.dp, Color(0xCC34D399)), TopBarPillShape)
                    .clickable { onOpenBranchTree?.invoke() }
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                    .testTag("chat_branch_tree_button"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "🌿 Dallar ($branchFamilyCount)",
                    color = Color(0xFFD1FAE5),
                    fontSize = 11.2.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = InterFontFamily,
                    maxLines = 1
                )
            }
        }

        if (isTokenCounterEnabled) {
            val fillRatio = tokenMetrics.fillFraction.coerceIn(0f, 1f)
            val accentColor = when {
                fillRatio > 0.85f -> Color(0xFFF87171) // Crimson
                fillRatio >= 0.60f -> Color(0xFFFBBF24) // Amber
                else -> Color(0xFFC084FC) // Lavender
            }
            val labelText = "${formatCompactTokens(tokenMetrics.totalEstimatedTokens)} / ${formatCompactTokens(tokenMetrics.contextWindowTokens)}"
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0x991C0B36))
                    .border(BorderStroke(0.95.dp, accentColor.copy(alpha = 0.78f)), RoundedCornerShape(14.dp))
                    .clickable { onOpenTokenBreakdown() }
                    .padding(horizontal = 10.dp, vertical = 3.dp)
                    .testTag("chat_token_counter_badge"),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = "🧮 $labelText",
                    color = Color(0xFFF5F3FF),
                    fontSize = 10.8.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = InterFontFamily,
                    maxLines = 1
                )
                Box(
                    modifier = Modifier
                        .width(74.dp)
                        .height(3.dp)
                        .clip(TopBarPillShape)
                        .background(Color(0x44FFFFFF))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(fillRatio.coerceAtLeast(0.04f))
                            .fillMaxHeight()
                            .clip(TopBarPillShape)
                            .background(accentColor)
                    )
                }
            }
        }

        if (showMultiBot) {
            Row(
                modifier = Modifier
                    .clip(TopBarPillShape)
                    .background(if (activeGuestCount > 0) Color(0xAA2F1758) else Color(0x881A0B34))
                    .border(
                        BorderStroke(
                            0.95.dp,
                            if (activeGuestCount > 0) Color(0xCCFBBF24) else Color(0x88D8B4FE)
                        ),
                        TopBarPillShape
                    )
                    .clickable { onOpenGuestPicker?.invoke() }
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                    .testTag("chat_multi_bot_picker_button"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (activeGuestCount > 0) "👥 Sahne ($activeGuestCount/2)" else "👥 Sahneye Bot Ekle",
                    color = if (activeGuestCount > 0) Color(0xFFFEF3C7) else Color(0xFFF3E8FF),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = InterFontFamily,
                    maxLines = 1
                )
            }
        }

        if (showTimeline) {
            Row(
                modifier = Modifier
                    .clip(TopBarPillShape)
                    .background(Color(0x881A0B34))
                    .border(BorderStroke(0.95.dp, Color(0x99C084FC)), TopBarPillShape)
                    .clickable { onOpenMemoryTimeline?.invoke() }
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                    .testTag("open_memory_timeline_button"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "⏳ Zaman Çizelgesi",
                    color = Color(0xFFF3E8FF),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = InterFontFamily,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun ChatTokenBreakdownDialog(
    bot: BotEntity,
    metrics: com.example.ui.viewmodel.TokenContextMetrics,
    onDismiss: () -> Unit
) {
    val pct = metrics.fillPercent
    val accent = when {
        metrics.fillFraction > 0.85f -> Color(0xFFF87171)
        metrics.fillFraction >= 0.60f -> Color(0xFFFBBF24)
        else -> Color(0xFFC084FC)
    }
    com.example.ui.components.MorCamDialogShell(
        onDismissRequest = onDismiss,
        title = "Bağlam & Token Dağılımı",
        subtitle = "Doluluk: %$pct · Rota: ${metrics.ragRouteMode.name}"
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("token_breakdown_dialog"),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(TopBarPillShape)
                    .background(Color(0x33FFFFFF))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(metrics.fillFraction.coerceIn(0.02f, 1f))
                        .fillMaxHeight()
                        .clip(TopBarPillShape)
                        .background(accent)
                )
            }
            @Composable
            fun MetricRow(label: String, value: String) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = label,
                        color = MorCamTokens.LavenderMuted,
                        fontSize = 12.sp,
                        fontFamily = InterFontFamily
                    )
                    Text(
                        text = value,
                        color = MorCamTokens.SilverLavenderBright,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = InterFontFamily
                    )
                }
            }
            MetricRow("Sistem Yönergesi", "${formatCompactTokens(metrics.systemTokens)} tok")
            MetricRow("Hafıza (L1–L3 + RAG)", "${formatCompactTokens(metrics.memoryTokens)} tok")
            MetricRow("Aktif Mesajlar", "${formatCompactTokens(metrics.messagesTokens)} tok")
            MetricRow(
                "Bağlam Penceresi",
                "${formatCompactTokens(metrics.totalEstimatedTokens)} / ${formatCompactTokens(metrics.contextWindowTokens)}"
            )
            com.example.ui.components.MorCamDivider()
            MetricRow("Son Tur (Giriş / Çıkış)", "${metrics.lastPromptTokens} / ${metrics.lastCandidateTokens}")
            MetricRow(
                "Kümülatif Sohbet Tokeni",
                "${formatCompactTokens(bot.totalPromptTokens)} in · ${formatCompactTokens(bot.totalCandidateTokens)} out"
            )
            Spacer(modifier = Modifier.height(4.dp))
            com.example.ui.components.MorCamCapsuleButton(
                text = "Kapat",
                onClick = onDismiss,
                variant = com.example.ui.components.MorCamButtonVariant.Secondary,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/**
 * Modular Mor Cam Search Bar with:
 * - Instant query filtering
 * - Direct ⭐ Yıldızlananlar Mor Cam shortcut pill
 * - Live `1 / N` result counter + ↑ / ↓ match navigation controls
 */
@Composable
internal fun ChatSearchBarAndNavigation(
    visible: Boolean,
    localSearchQuery: String,
    matchCount: Int,
    activeMatchIndex: Int,
    starredCount: Int,
    rootSize: IntSize,
    blurredBgBitmap: ImageBitmap,
    onQueryChange: (String) -> Unit,
    onClearQuery: () -> Unit,
    onPrevMatch: () -> Unit,
    onNextMatch: () -> Unit,
    onOpenStarredSheet: () -> Unit
) {
    val quick = LocalCosmicMotionPolicy.current.shouldUseQuickTransitions
    val enterMs = if (quick) 80 else 220
    val exitMs = if (quick) 60 else 180
    val safeStarred = starredCount.coerceAtLeast(0)
    val searchFocusRequester = remember { androidx.compose.ui.focus.FocusRequester() }
    val keyboardController = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current

    androidx.compose.runtime.LaunchedEffect(visible) {
        if (visible) {
            kotlinx.coroutines.delay(90L)
            try {
                searchFocusRequester.requestFocus()
                keyboardController?.show()
            } catch (_: Exception) {}
        } else {
            keyboardController?.hide()
            focusManager.clearFocus(force = true)
        }
    }

    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(tween(enterMs, easing = FastOutSlowInEasing)) { -it } + fadeIn(tween(enterMs)),
        exit = slideOutVertically(tween(exitMs)) { -it } + fadeOut(tween(exitMs))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MorCamGlassTextField(
                    value = localSearchQuery,
                    onValueChange = onQueryChange,
                    placeholder = "Mesajlarda ara...",
                    leadingIcon = Icons.Default.Search,
                    singleLine = true,
                    minHeight = 46.dp,
                    focusRequester = searchFocusRequester,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        imeAction = androidx.compose.ui.text.input.ImeAction.Search
                    ),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                        onSearch = {
                            keyboardController?.hide()
                            focusManager.clearFocus(force = true)
                        }
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .aetheriaBackdropBlur(rootSize, blurredBgBitmap, alpha = 0.55f)
                        .testTag("chat_search_input"),
                    trailingContent = if (localSearchQuery.isNotEmpty()) {
                        {
                            MorCamCircleIconButton(
                                icon = Icons.Default.Close,
                                contentDescription = "Aramayı Temizle",
                                onClick = onClearQuery,
                                size = 36.dp
                            )
                        }
                    } else null
                )

                Row(
                    modifier = Modifier
                        .height(44.dp)
                        .clip(TopBarPillShape)
                        .aetheriaBackdropBlur(rootSize, blurredBgBitmap, alpha = 0.62f)
                        .background(StarredPillBgBrush)
                        .border(BorderStroke(1.dp, StarredPillBorderBrush), TopBarPillShape)
                        .clickable {
                            keyboardController?.hide()
                            focusManager.clearFocus(force = true)
                            onOpenStarredSheet()
                        }
                        .padding(horizontal = 12.dp)
                        .testTag("chat_search_starred_button"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Star,
                        contentDescription = "Yıldızlanan Mesajlar",
                        tint = Color(0xFFFDE68A),
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = if (safeStarred > 0) "Yıldızlı ($safeStarred)" else "Yıldızlı",
                        color = Color(0xFFFAF5FF),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = InterFontFamily
                    )
                }
            }

            AnimatedVisibility(
                visible = localSearchQuery.isNotBlank(),
                enter = fadeIn(tween(if (quick) 60 else 180)) + expandVertically(tween(if (quick) 60 else 180)),
                exit = fadeOut(tween(if (quick) 60 else 140)) + shrinkVertically(tween(if (quick) 60 else 140))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(TopBarPillShape)
                        .aetheriaBackdropBlur(rootSize, blurredBgBitmap, alpha = 0.58f)
                        .background(Color(0x881A0A36))
                        .border(BorderStroke(0.85.dp, MorCamTokens.RimGradient), TopBarPillShape)
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = formatSearchMatchCounter(activeMatchIndex, matchCount),
                        color = if (matchCount > 0) MorCamTokens.SilverLavenderBright else MorCamTokens.LavenderMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = InterFontFamily,
                        modifier = Modifier.testTag("chat_search_match_counter")
                    )

                    if (matchCount > 0) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(Color(0x664C1D95))
                                    .border(0.85.dp, Color(0xAAD8B4FE), CircleShape)
                                    .clickable {
                                        keyboardController?.hide()
                                        focusManager.clearFocus(force = true)
                                        onPrevMatch()
                                    }
                                    .testTag("chat_search_prev_button"),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowUp,
                                    contentDescription = "Önceki eşleşme",
                                    tint = Color.White,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(Color(0x664C1D95))
                                    .border(0.85.dp, Color(0xAAD8B4FE), CircleShape)
                                    .clickable {
                                        keyboardController?.hide()
                                        focusManager.clearFocus(force = true)
                                        onNextMatch()
                                    }
                                    .testTag("chat_search_next_button"),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowDown,
                                    contentDescription = "Sonraki eşleşme",
                                    tint = Color.White,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Isolated TTS status banner that collects speakingMessageIdFlow locally,
 * preventing top-level ChatScreen recompositions when TTS starts or stops.
 */
@Composable
internal fun ChatSpeakingStatusBanner(
    speakingMessageIdFlow: StateFlow<String?>,
    isImeVisible: Boolean,
    rootSize: IntSize,
    blurredBgBitmap: ImageBitmap,
    onStopSpeaking: () -> Unit
) {
    val quick = LocalCosmicMotionPolicy.current.shouldUseQuickTransitions
    val speakingMessageId by speakingMessageIdFlow.collectAsStateWithLifecycle()
    val isSpeaking = speakingMessageId != null

    AnimatedVisibility(
        visible = isSpeaking && !isImeVisible,
        enter = fadeIn(tween(if (quick) 70 else 200)) + expandVertically(tween(if (quick) 70 else 200)),
        exit = fadeOut(tween(if (quick) 60 else 160)) + shrinkVertically(tween(if (quick) 60 else 160))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp)
                .clip(TopBarPillShape)
                .aetheriaBackdropBlur(rootSize, blurredBgBitmap, alpha = 0.62f)
                .background(SpeakingBannerBgBrush)
                .border(BorderStroke(1.dp, MorCamTokens.RimGradient), TopBarPillShape)
                .padding(start = 14.dp, end = 6.dp, top = 5.dp, bottom = 5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CosmicVoiceEqualizer(
                        active = isSpeaking,
                        barCount = 5,
                        color = MorCamTokens.LavenderLight,
                        height = 15.dp
                    )
                    Text(
                        text = "Sesli okunuyor...",
                        color = MorCamTokens.SilverLavenderBright,
                        fontFamily = LiterarySerifFontFamily,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                MorCamChipPill(
                    label = "Durdur",
                    selected = true,
                    icon = Icons.Default.Stop,
                    onClick = onStopSpeaking
                )
            }
        }
    }
}
