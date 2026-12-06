package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.animation.CosmicMotionSpecs
import com.example.ui.animation.cosmicFloatingLevitation
import com.example.ui.animation.cosmicTapSpring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import com.example.ui.animation.CosmicSparkleBurst
import com.example.ui.animation.cosmicPopOnTrigger
import com.example.ui.theme.LiterarySerifFontFamily
import androidx.compose.foundation.background
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.local.BotEntity

/**
 * Modular 1:1 Mor Cam Bottom Input Dock containing:
 * - (+) RP & Sahne Araçları Drawer
 * - 3 Quick-Suggestion Glass Cards Plate (Sahneyi Derinleştir / Ne Yapmalıyım? / Düzenle)
 * - Translucent Glass Input Bar Plate ((+), BasicTextField, 📎 Background Picker, ➤ Send Burst)
 */
@Composable
internal fun ChatBottomInputDock(
    inputText: String,
    isSending: Boolean,
    canEditLastMessage: Boolean,
    showPlusToolkit: Boolean,
    sendBurstTrigger: Int,
    rootSize: IntSize,
    blurredBgBitmap: ImageBitmap,
    refGlassBitmaps: AetheriaRefGlassBitmaps,
    onInputTextChange: (String) -> Unit,
    onTogglePlusToolkit: () -> Unit,
    onDismissPlusToolkit: () -> Unit,
    onOpenStarredSheet: () -> Unit,
    onContinueScene: () -> Unit,
    onSendMessage: (String) -> Unit,
    onEditLastMessage: () -> Unit,
    onOpenBackgroundPicker: () -> Unit,
    onTriggerSendBurst: () -> Unit,
    onStopGeneration: (() -> Unit)? = null,
    onCopyTranscript: (() -> Unit)? = null,
    onShareTranscript: (() -> Unit)? = null,
    onOpenStoryStats: (() -> Unit)? = null,
    onOpenBookmarks: (() -> Unit)? = null,
    autoTtsEnabled: Boolean = false,
    onToggleAutoTts: (() -> Unit)? = null,
    onOpenDirector: (() -> Unit)? = null,
    onOpenScratchpad: (() -> Unit)? = null,
    onJumpToStart: (() -> Unit)? = null,
    activeGuestBots: List<BotEntity> = emptyList(),
    onTriggerCrossTalk: (() -> Unit)? = null
) {
    val isMultiBotSceneEnabled by com.example.util.AppFeatureFlags.multiBotScene.collectAsStateWithLifecycle()
    val keyboardController = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val sendAndDismissKeyboard: (String) -> Unit = { text ->
        keyboardController?.hide()
        focusManager.clearFocus(force = true)
        onSendMessage(text)
    }
    Box(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
                .padding(top = 4.dp, bottom = 4.dp)
        ) {
            ChatPlusToolkitDrawer(
                visible = showPlusToolkit,
                isSending = isSending,
                // Pass empty string when closed so typing in BasicTextField skips recomposing the drawer!
                inputText = if (showPlusToolkit) inputText else "",
                rootSize = rootSize,
                blurredBgBitmap = blurredBgBitmap,
                onDismiss = onDismissPlusToolkit,
                onOpenStarredSheet = onOpenStarredSheet,
                onContinueScene = {
                    keyboardController?.hide()
                    focusManager.clearFocus(force = true)
                    onContinueScene()
                },
                onSendPrompt = sendAndDismissKeyboard,
                onUpdateInputText = onInputTextChange,
                onCopyTranscript = onCopyTranscript,
                onShareTranscript = onShareTranscript,
                onOpenStoryStats = onOpenStoryStats,
                onOpenBookmarks = onOpenBookmarks,
                autoTtsEnabled = autoTtsEnabled,
                onToggleAutoTts = onToggleAutoTts,
                onOpenDirector = onOpenDirector,
                onOpenScratchpad = onOpenScratchpad,
                onJumpToStart = onJumpToStart
            )

            if (isMultiBotSceneEnabled && activeGuestBots.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (onTriggerCrossTalk != null) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(
                                    Brush.horizontalGradient(
                                        listOf(Color(0xAA4C1D95), Color(0xAA1E3A8A))
                                    )
                                )
                                .border(BorderStroke(0.95.dp, Color(0xCCFBBF24)), RoundedCornerShape(50))
                                .clickable(enabled = !isSending) {
                                    keyboardController?.hide()
                                    focusManager.clearFocus(force = true)
                                    onDismissPlusToolkit()
                                    onTriggerCrossTalk()
                                }
                                .padding(horizontal = 11.dp, vertical = 5.dp)
                                .testTag("multi_bot_crosstalk_button")
                        ) {
                            Text(
                                text = "✨ Karakterleri Konuştur",
                                color = if (isSending) Color(0x88FFFFFF) else Color(0xFFFEF3C7),
                                fontSize = 11.5.sp,
                                fontFamily = LiterarySerifFontFamily,
                                maxLines = 1
                            )
                        }
                    }
                    activeGuestBots.forEach { guest ->
                        val guestName = guest.aiName.ifBlank { guest.universeName }.ifBlank { "Konuk" }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(Color(0x99192638))
                                .border(BorderStroke(0.9.dp, Color(0xAA34D399)), RoundedCornerShape(50))
                                .clickable(enabled = !isSending) {
                                    val mention = "@$guestName "
                                    val next = if (inputText.isBlank()) mention else "${inputText.trimEnd()} $mention"
                                    onInputTextChange(next)
                                }
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                                .testTag("guest_mention_chip_${guest.id}")
                        ) {
                            Text(
                                text = "@$guestName",
                                color = Color(0xFFD1FAE5),
                                fontSize = 11.2.sp,
                                fontFamily = LiterarySerifFontFamily,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            ChatQuickCardsGlassPlate(
                isSending = isSending,
                canEditLastMessage = canEditLastMessage,
                refGlassBitmaps = refGlassBitmaps,
                onSendMessage = sendAndDismissKeyboard,
                onEditLastMessage = onEditLastMessage
            )

            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(841f / 138f)
            ) {
                val barW = maxWidth
                val barH = maxHeight

                Canvas(modifier = Modifier.fillMaxSize()) {
                    if (refGlassBitmaps.inputBarNoText.width > 1) {
                        drawImage(
                            image = refGlassBitmaps.inputBarNoText,
                            dstOffset = androidx.compose.ui.unit.IntOffset.Zero,
                            dstSize = IntSize(
                                kotlin.math.round(size.width).toInt().coerceAtLeast(1),
                                kotlin.math.round(size.height).toInt().coerceAtLeast(1)
                            ),
                            filterQuality = FilterQuality.High
                        )
                    }
                }

                val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
                Box(
                    modifier = Modifier
                        .offset(x = barW * (22f / 841f), y = barH * (16f / 138f))
                        .size(width = barW * (124f / 841f), height = barH * (106f / 138f))
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClickLabel = "RP ve sahne araçları",
                            onClick = {
                                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                                onTogglePlusToolkit()
                            }
                        )
                        .testTag("chat_plus_toolkit_button")
                )

                Box(
                    modifier = Modifier
                        .offset(x = barW * (178f / 841f), y = barH * (26f / 138f))
                        .size(width = barW * (402f / 841f), height = barH * (86f / 138f)),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (inputText.isEmpty()) {
                        Text(
                            text = "Bir mesaj yazın...",
                            color = Color(0xFFE9D5FF).copy(alpha = 0.85f),
                            fontSize = 15.sp,
                            fontFamily = LiterarySerifFontFamily
                        )
                    }
                    BasicTextField(
                        value = inputText,
                        onValueChange = onInputTextChange,
                        textStyle = TextStyle(
                            color = Color.White,
                            fontSize = 15.5.sp,
                            fontFamily = LiterarySerifFontFamily
                        ),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.Sentences
                        ),
                        cursorBrush = SolidColor(Color(0xFFE9D5FF)),
                        maxLines = 5,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("chat_input_field")
                    )
                }

                Box(
                    modifier = Modifier
                        .offset(x = barW * (586f / 841f), y = barH * (24f / 138f))
                        .size(width = barW * (88f / 841f), height = barH * (90f / 138f))
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClickLabel = "Sohbet arka planı seç",
                            onClick = onOpenBackgroundPicker
                        )
                        .testTag("chat_background_picker_button")
                )

                val canSendNow = !isSending && inputText.trim().isNotEmpty()
                val canStopNow = isSending && onStopGeneration != null
                val sendInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .offset(x = barW * (695f / 841f), y = barH * (12f / 138f))
                        .size(width = barW * (130f / 841f), height = barH * (114f / 138f))
                        .cosmicTapSpring(
                            interactionSource = sendInteraction,
                            enabled = canSendNow || canStopNow,
                            pressedScale = 0.88f,
                            cornerRadius = 40.dp
                        )
                        .cosmicPopOnTrigger(triggerKey = sendBurstTrigger, peakScale = 1.15f)
                        .clip(CircleShape)
                        .clickable(
                            enabled = canSendNow || canStopNow,
                            interactionSource = sendInteraction,
                            indication = null,
                            onClickLabel = if (canStopNow) "Yanıtı durdur" else "Mesajı gönder"
                        ) {
                            haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                            if (canStopNow) {
                                onStopGeneration?.invoke()
                            } else {
                                val text = inputText.trim()
                                if (text.isNotBlank() && !isSending) {
                                    onTriggerSendBurst()
                                    onInputTextChange("")
                                    sendAndDismissKeyboard(text)
                                }
                            }
                        }
                        .testTag(if (canStopNow) "stop_generation_button" else "send_message_button"),
                    contentAlignment = Alignment.Center
                ) {
                    if (canStopNow) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.radialGradient(
                                        listOf(Color(0xE67E1D4E), Color(0xD93B0D2C))
                                    )
                                )
                                .border(1.3.dp, Color(0xFFFCA5A5), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(Color.White)
                            )
                        }
                    } else {
                        CosmicSparkleBurst(
                            triggerKey = sendBurstTrigger,
                            accentColor = Color(0xFFE9D5FF),
                            secondaryColor = Color(0xFFA855F7),
                            particleCount = 10,
                            maxRadius = 30.dp,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }
    }
}

/**
 * Interactive (+) RP & Sahne Araçları Drawer — includes direct ⭐ Yıldızlananlar shortcut
 * alongside scene continuation, deepening, fate dice, time skip, atmosphere & inner thoughts.
 */
@Composable
internal fun ChatPlusToolkitDrawer(
    visible: Boolean,
    isSending: Boolean,
    inputText: String,
    rootSize: IntSize,
    blurredBgBitmap: ImageBitmap,
    onDismiss: () -> Unit,
    onOpenStarredSheet: () -> Unit,
    onContinueScene: () -> Unit,
    onSendPrompt: (String) -> Unit,
    onUpdateInputText: (String) -> Unit,
    onCopyTranscript: (() -> Unit)? = null,
    onShareTranscript: (() -> Unit)? = null,
    onOpenStoryStats: (() -> Unit)? = null,
    onOpenBookmarks: (() -> Unit)? = null,
    autoTtsEnabled: Boolean = false,
    onToggleAutoTts: (() -> Unit)? = null,
    onOpenDirector: (() -> Unit)? = null,
    onOpenScratchpad: (() -> Unit)? = null,
    onJumpToStart: (() -> Unit)? = null
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180)) + expandVertically(tween(180)),
        exit = fadeOut(tween(140)) + shrinkVertically(tween(140))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val latestInputText by rememberUpdatedState(inputText)
            val latestIsSending by rememberUpdatedState(isSending)
            val toolSpecs = remember(autoTtsEnabled) {
                listOf(
                    Triple("⭐ Yıldızlananlar", "plus_toolkit_starred_button", "starred"),
                    Triple("⏩ Devam Et", "plus_toolkit_continue", "continue"),
                    Triple("✨ Sahneyi Derinleştir", "plus_toolkit_deepen", "deepen"),
                    Triple("💡 Ne Yapmalıyım?", "plus_toolkit_suggest", "suggest"),
                    Triple("✨ *Eylem Ekle*", "plus_toolkit_action", "action"),
                    Triple("🎲 Kader Zarı", "plus_toolkit_dice", "dice"),
                    Triple("⏳ Zaman Atla", "plus_toolkit_timeskip", "timeskip"),
                    Triple("🌌 Ortamı Betimle", "plus_toolkit_describe", "describe"),
                    Triple("🧠 İç Ses", "plus_toolkit_inner", "inner"),
                    Triple("📋 Hikayeyi Kopyala", "plus_toolkit_copy_transcript", "copy"),
                    Triple("📤 Hikayeyi Paylaş", "plus_toolkit_share_transcript", "share"),
                    Triple("📊 Hikaye İstatistikleri", "plus_toolkit_story_stats", "stats"),
                    Triple("🔖 Yer İmleri", "plus_toolkit_bookmarks", "bookmarks"),
                    Triple(if (autoTtsEnabled) "🔊 Oto-Ses: Açık" else "🔇 Oto-Ses: Kapalı", "plus_toolkit_auto_tts", "auto_tts"),
                    Triple("🎭 Yönetmen", "plus_toolkit_director", "director"),
                    Triple("📝 Not Defteri", "plus_toolkit_scratchpad", "scratchpad"),
                    Triple("⏮ Başa Dön", "plus_toolkit_jump_start", "jump_start")
                )
            }
            toolSpecs.forEach { (label, tag, key) ->
                val requiresIdleSend = key in setOf("continue", "deepen", "suggest", "dice", "timeskip", "describe", "inner")
                val pillEnabled = !requiresIdleSend || !isSending
                Box(
                    modifier = Modifier
                        .height(36.dp)
                        .graphicsLayer { alpha = if (pillEnabled) 1f else 0.45f }
                        .morCamOuterGlow(cornerRadius = 18.dp, shadowAlpha = 0.28f, rimGlowAlpha = 0.26f, bottomFlareAlpha = 0.56f)
                        .clip(RoundedCornerShape(50))
                        .aetheriaBackdropBlur(rootSize, blurredBgBitmap, alpha = 0.65f)
                        .morCamGlassSurface(
                            baseSmokeColor = Color(0x2816072C),
                            topRightFrostAlpha = 0.20f,
                            topLeftFrostAlpha = 0.12f,
                            topStarFrostAlpha = 0f,
                            bottomEdgeRefractionAlpha = 0.18f
                        )
                        .border(
                            BorderStroke(0.9.dp, Color(0xCCE9D5FF)),
                            RoundedCornerShape(50)
                        )
                        .morCamTopAndBottomSpecular(cornerRadius = 18.dp, topSheenAlpha = 0.24f, bottomFlareAlpha = 0.60f)
                        .clickable(enabled = pillEnabled) {
                            when (key) {
                                "starred" -> {
                                    onDismiss()
                                    onOpenStarredSheet()
                                }
                                "continue" -> {
                                    onDismiss()
                                    if (!latestIsSending) onContinueScene()
                                }
                                "deepen" -> {
                                    onDismiss()
                                    if (!latestIsSending) {
                                        onSendPrompt("Mevcut sahneyi kesmeden ortam atmosferini, karakterin iç sesini ve duygusal gerilimi edebi olarak derinleştir.")
                                    }
                                }
                                "suggest" -> {
                                    onDismiss()
                                    if (!latestIsSending) {
                                        onSendPrompt("Şu anki roman kurgusunda yapabileceğim 3 farklı dramatik hamle (1. Karanlık/Riskli hamle, 2. Tutkulu/Duygusal hamle, 3. Stratejik hamle) öner ve sahneyi sürdür.")
                                    }
                                }
                                "action" -> {
                                    val t = latestInputText.trim()
                                    val next = if (t.isBlank()) "*...*" else if (t.startsWith("*") && t.endsWith("*")) t.trim('*') else "*$t*"
                                    onUpdateInputText(next)
                                    onDismiss()
                                }
                                "dice" -> {
                                    onDismiss()
                                    if (!latestIsSending) onSendPrompt("*Beklenmedik bir gelişme yaşanır ve sahnenin dengesi aniden değişir.*")
                                }
                                "timeskip" -> {
                                    onDismiss()
                                    if (!latestIsSending) onSendPrompt("*Aradan biraz zaman geçer; sahne bir sonraki kritik ana ilerler.*")
                                }
                                "describe" -> {
                                    onDismiss()
                                    if (!latestIsSending) onSendPrompt("Lütfen şu an bulunduğumuz ortamı, ışığı, sesleri ve atmosferi tüm duyularla hissettirecek şekilde betimle.")
                                }
                                "inner" -> {
                                    onDismiss()
                                    if (!latestIsSending) onSendPrompt("Karakterin şu an dışarıya belli etmediği gerçek iç düşüncelerini ve duygularını hissettirerek devam et.")
                                }
                                "copy" -> {
                                    onDismiss()
                                    onCopyTranscript?.invoke()
                                }
                                "share" -> {
                                    onDismiss()
                                    onShareTranscript?.invoke()
                                }
                                "stats" -> {
                                    onDismiss()
                                    onOpenStoryStats?.invoke()
                                }
                                "bookmarks" -> {
                                    onDismiss()
                                    onOpenBookmarks?.invoke()
                                }
                                "auto_tts" -> {
                                    onDismiss()
                                    onToggleAutoTts?.invoke()
                                }
                                "director" -> {
                                    onDismiss()
                                    onOpenDirector?.invoke()
                                }
                                "scratchpad" -> {
                                    onDismiss()
                                    onOpenScratchpad?.invoke()
                                }
                                "jump_start" -> {
                                    onDismiss()
                                    onJumpToStart?.invoke()
                                }
                            }
                        }
                        .testTag(tag)
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        color = Color.White,
                        fontSize = 12.5.sp,
                        fontFamily = LiterarySerifFontFamily
                    )
                }
            }
        }
    }
}

/**
 * Isolated quick-suggestion glass plate that takes no `inputText` parameter, so typing
 * keystrokes inside BasicTextField never recomposes or redraws this Canvas plate.
 */
@Composable
private fun ChatQuickCardsGlassPlate(
    isSending: Boolean,
    canEditLastMessage: Boolean,
    refGlassBitmaps: AetheriaRefGlassBitmaps,
    onSendMessage: (String) -> Unit,
    onEditLastMessage: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(841f / 138f)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            if (refGlassBitmaps.quickCards.width > 1) {
                drawImage(
                    image = refGlassBitmaps.quickCards,
                    dstOffset = androidx.compose.ui.unit.IntOffset.Zero,
                    dstSize = IntSize(
                        kotlin.math.round(size.width).toInt().coerceAtLeast(1),
                        kotlin.math.round(size.height).toInt().coerceAtLeast(1)
                    ),
                    filterQuality = FilterQuality.High
                )
            }
        }

        val quickHaptic = androidx.compose.ui.platform.LocalHapticFeedback.current
        Row(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .weight(0.36f)
                    .clickable(
                        enabled = !isSending,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        quickHaptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                        onSendMessage("Mevcut sahneyi kesmeden ortam atmosferini, karakterin iç sesini ve duygusal gerilimi edebi olarak derinleştir.")
                    }
            )
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .weight(0.33f)
                    .clickable(
                        enabled = !isSending,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        quickHaptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                        onSendMessage("Şu anki roman kurgusunda yapabileceğim 3 farklı dramatik hamle (1. Karanlık/Riskli hamle, 2. Tutkulu/Duygusal hamle, 3. Stratejik hamle) öner ve sahneyi sürdür.")
                    }
            )
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .weight(0.31f)
                    .clickable(
                        enabled = canEditLastMessage,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {
                            quickHaptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                            onEditLastMessage()
                        }
                    )
            )
        }
    }
}

/**
 * Floating Mor Cam "En Aşağı İn" button shown when the user scrolls >= 2 messages above the bottom.
 */
@Composable
internal fun ChatScrollToBottomFab(
    visible: Boolean,
    rootSize: IntSize,
    blurredBgBitmap: ImageBitmap,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = slideInVertically(CosmicMotionSpecs.snappyOrb()) { it / 2 } +
            scaleIn(CosmicMotionSpecs.snappyOrb(), initialScale = 0.82f) +
            fadeIn(tween(180)),
        exit = slideOutVertically(tween(180)) { it / 2 } +
            scaleOut(tween(160), targetScale = 0.85f) +
            fadeOut(tween(140))
    ) {
        val scrollBtnInteraction = remember { MutableInteractionSource() }
        Box(
            modifier = Modifier
                .cosmicFloatingLevitation(amplitudeDp = 2.5.dp, durationMs = 2200)
                .cosmicTapSpring(
                    interactionSource = scrollBtnInteraction,
                    pressedScale = 0.92f,
                    cornerRadius = 22.dp
                )
                .morCamOuterGlow(cornerRadius = 22.dp, shadowAlpha = 0.32f, rimGlowAlpha = 0.28f, bottomFlareAlpha = 0.56f)
                .clip(RoundedCornerShape(50))
                .aetheriaBackdropBlur(rootSize, blurredBgBitmap, alpha = 0.72f)
                .morCamGlassSurface(
                    baseSmokeColor = Color(0x28180832),
                    topRightFrostAlpha = 0.24f,
                    topLeftFrostAlpha = 0.16f,
                    topStarFrostAlpha = 0f,
                    bottomEdgeRefractionAlpha = 0.20f
                )
                .border(
                    BorderStroke(
                        0.9.dp,
                        Brush.linearGradient(
                            listOf(Color(0xE0F3E8FF), Color(0x66A855F7), Color(0xD8E9D5FF))
                        )
                    ),
                    RoundedCornerShape(50)
                )
                .morCamTopAndBottomSpecular(cornerRadius = 22.dp, topSheenAlpha = 0.26f, bottomFlareAlpha = 0.82f)
                .clickable(
                    interactionSource = scrollBtnInteraction,
                    indication = null,
                    onClick = onClick
                )
                .testTag("chat_scroll_to_bottom_button")
                .padding(horizontal = 15.dp, vertical = 10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = "En aşağı in",
                    tint = Color(0xFFFBF8FF),
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = "En Aşağı İn",
                    color = Color(0xFFFBF8FF),
                    fontSize = 11.8.sp,
                    fontFamily = LiterarySerifFontFamily
                )
            }
        }
    }
}
