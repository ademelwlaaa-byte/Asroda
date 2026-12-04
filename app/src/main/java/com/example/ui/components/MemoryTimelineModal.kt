package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.EmojiEvents
import androidx.compose.material.icons.filled.HistoryEdu
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material.icons.filled.Update
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.BotEntity
import com.example.data.local.MemoryCheckpointEntity
import com.example.data.local.MemoryEventEntity
import com.example.data.local.MilestoneEntity
import com.example.data.repository.TimePerceptionEngine
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.LiterarySerifFontFamily
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class TimelineEntryCategory(val labelTr: String) {
    ALL("Tümü"),
    MEMORY("Anılar"),
    SUMMARY("Özetler"),
    MILESTONE("Dönüm Noktaları")
}

data class MemoryTimelineEntry(
    val id: String,
    val storyDay: Long,
    val timestamp: Long,
    val category: TimelineEntryCategory,
    val title: String,
    val detail: String,
    val badge: String = "",
    val isBranchNode: Boolean = false
)

data class MemoryTimelineDayGroup(
    val storyDay: Long,
    val dayLabel: String,
    val entries: List<MemoryTimelineEntry>
)

/**
 * Pure Kotlin chronological aggregator merging Living Memories, Checkpoints, Milestones,
 * and Child Branch points grouped by Story Day (`Gün #1`, `Gün #2`, ...).
 */
object MemoryTimelineBuilder {

    fun buildChronologicalGroups(
        events: List<MemoryEventEntity>,
        checkpoints: List<MemoryCheckpointEntity>,
        milestones: List<MilestoneEntity>,
        childBranches: List<BotEntity> = emptyList(),
        filterCategory: TimelineEntryCategory = TimelineEntryCategory.ALL,
        searchQuery: String = ""
    ): List<MemoryTimelineDayGroup> {
        val entries = mutableListOf<MemoryTimelineEntry>()

        for (ev in events) {
            if (ev.supersededBy != null) continue
            val day = ev.storyDayIndex.coerceAtLeast(1L)
            entries.add(
                MemoryTimelineEntry(
                    id = "ev_${ev.id}",
                    storyDay = day,
                    timestamp = ev.timestamp,
                    category = TimelineEntryCategory.MEMORY,
                    title = if (ev.storyCalendarDateStr.isNotBlank()) "Yaşayan Anı · ${ev.storyCalendarDateStr}" else "Yaşayan Anı",
                    detail = ev.description.trim(),
                    badge = "Önem ${ev.importanceScore}"
                )
            )
        }

        for (cp in checkpoints) {
            val inferredDay = inferDayForTimestamp(cp.timestamp, events)
            entries.add(
                MemoryTimelineEntry(
                    id = "cp_${cp.id}",
                    storyDay = inferredDay,
                    timestamp = cp.timestamp,
                    category = TimelineEntryCategory.SUMMARY,
                    title = "Bölüm Özeti #${cp.checkpointNumber}",
                    detail = cp.summaryText.trim(),
                    badge = "Mesaj ${cp.messageRangeStart}–${cp.messageRangeEnd}"
                )
            )
        }

        for (ms in milestones) {
            val inferredDay = extractDayFromTitle(ms.title) ?: inferDayForTimestamp(ms.reachedAt, events)
            entries.add(
                MemoryTimelineEntry(
                    id = "ms_${ms.id}",
                    storyDay = inferredDay,
                    timestamp = ms.reachedAt,
                    category = TimelineEntryCategory.MILESTONE,
                    title = "${ms.emoji} ${ms.displayTitle}".trim(),
                    detail = "Yakınlık ${ms.affectionAtTime} · Güven ${ms.trustAtTime}",
                    badge = "Dönüm Noktası"
                )
            )
        }

        for (br in childBranches) {
            if (br.parentBotId.isBlank()) continue
            val ts = if (br.branchCreatedAt > 0L) br.branchCreatedAt else br.updatedAt
            entries.add(
                MemoryTimelineEntry(
                    id = "br_${br.id}",
                    storyDay = br.storyDayCounter.coerceAtLeast(1L),
                    timestamp = ts,
                    category = TimelineEntryCategory.MILESTONE,
                    title = "🌿 Dal: ${br.branchLabel.ifBlank { "Paralel Evren" }}",
                    detail = br.branchPointPreview.ifBlank { "Bu noktadan paralel zaman çizgisi açıldı." },
                    badge = "Paralel Dal",
                    isBranchNode = true
                )
            )
        }

        val normalizedQuery = searchQuery.trim().lowercase(Locale.forLanguageTag("tr-TR"))
        val filtered = entries.filter { entry ->
            val catOk = filterCategory == TimelineEntryCategory.ALL || entry.category == filterCategory
            val queryOk = normalizedQuery.isBlank() ||
                entry.title.lowercase(Locale.forLanguageTag("tr-TR")).contains(normalizedQuery) ||
                entry.detail.lowercase(Locale.forLanguageTag("tr-TR")).contains(normalizedQuery) ||
                entry.badge.lowercase(Locale.forLanguageTag("tr-TR")).contains(normalizedQuery)
            catOk && queryOk
        }

        return filtered
            .groupBy { it.storyDay.coerceAtLeast(1L) }
            .toSortedMap()
            .map { (day, dayEntries) ->
                MemoryTimelineDayGroup(
                    storyDay = day,
                    dayLabel = "Gün #$day",
                    entries = dayEntries.sortedWith(compareBy<MemoryTimelineEntry> { it.timestamp }.thenBy { it.id })
                )
            }
    }

    private fun extractDayFromTitle(title: String): Long? {
        val match = Regex("""Gün\s*#?(\d+)""", RegexOption.IGNORE_CASE).find(title)
        return match?.groupValues?.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0L }
    }

    private fun inferDayForTimestamp(timestamp: Long, events: List<MemoryEventEntity>): Long {
        if (events.isEmpty()) return 1L
        val closestBefore = events
            .filter { it.timestamp <= timestamp && it.storyDayIndex > 0L }
            .maxByOrNull { it.timestamp }
        return closestBefore?.storyDayIndex?.coerceAtLeast(1L)
            ?: events.minByOrNull { kotlin.math.abs(it.timestamp - timestamp) }?.storyDayIndex?.coerceAtLeast(1L)
            ?: 1L
    }
}

@Composable
fun MemoryTimelineModal(
    botName: String,
    events: List<MemoryEventEntity>,
    checkpoints: List<MemoryCheckpointEntity>,
    milestones: List<MilestoneEntity>,
    childBranches: List<BotEntity>,
    onDismiss: () -> Unit,
    currentStoryDay: Long = 1L,
    currentCalendarDate: String = "",
    currentSceneTime: String = "",
    isRecalibratingTimeline: Boolean = false,
    recalibrationSummary: String? = null,
    onRecalibrateTimeline: (() -> Unit)? = null
) {
    var selectedCategory by remember { mutableStateOf(TimelineEntryCategory.ALL) }
    var searchQuery by remember { mutableStateOf("") }
    val timeFormat = remember { SimpleDateFormat("dd MMM HH:mm", Locale.forLanguageTag("tr-TR")) }

    val formattedCalendar = remember(currentCalendarDate) {
        if (currentCalendarDate.isNotBlank()) TimePerceptionEngine.formatStoryCalendarDateTurkish(currentCalendarDate) else ""
    }
    val formattedSlot = remember(currentSceneTime) {
        TimePerceptionEngine.prettySceneTime(currentSceneTime).ifBlank { "Belirtilmedi" }
    }
    val liveStoryTimeLabel = remember(currentStoryDay, formattedCalendar, formattedSlot) {
        buildList {
            add("Gün #${currentStoryDay.coerceAtLeast(1L)}")
            if (formattedCalendar.isNotBlank()) add(formattedCalendar)
            add("Vakit: $formattedSlot")
        }.joinToString(" · ")
    }

    val groups = remember(events, checkpoints, milestones, childBranches, selectedCategory, searchQuery) {
        MemoryTimelineBuilder.buildChronologicalGroups(
            events = events,
            checkpoints = checkpoints,
            milestones = milestones,
            childBranches = childBranches,
            filterCategory = selectedCategory,
            searchQuery = searchQuery
        )
    }

    val totalCount = remember(groups) { groups.sumOf { it.entries.size } }

    MorCamDialogShell(
        onDismissRequest = onDismiss,
        title = "Hafıza Zaman Çizelgesi",
        subtitle = "$botName · $totalCount kronolojik kayıt",
        icon = Icons.Default.Timeline
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("memory_timeline_modal"),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (onRecalibrateTimeline != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(
                            Brush.linearGradient(
                                listOf(Color(0x99251048), Color(0x8815082C))
                            )
                        )
                        .border(
                            BorderStroke(1.dp, Brush.linearGradient(listOf(Color(0xCCDDD6FE), Color(0x77A855F7)))),
                            RoundedCornerShape(18.dp)
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Schedule,
                                contentDescription = "Güncel Hikâye Zamanı",
                                tint = Color(0xFFE9D5FF),
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = liveStoryTimeLabel,
                                fontFamily = InterFontFamily,
                                color = Color(0xFFF5F3FF),
                                fontSize = 11.8.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0x40FBBF24))
                                .border(BorderStroke(0.75.dp, Color(0xAAFDE68A)), RoundedCornerShape(999.dp))
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = "YENİ SÜRÜM",
                                fontFamily = InterFontFamily,
                                color = Color(0xFFFEF3C7),
                                fontSize = 9.2.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.5.sp
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                Brush.horizontalGradient(
                                    if (isRecalibratingTimeline) {
                                        listOf(Color(0x884C1D95), Color(0x886D28D9))
                                    } else {
                                        listOf(Color(0xDD7C3AED), Color(0xDD9333EA))
                                    }
                                )
                            )
                            .border(
                                BorderStroke(0.95.dp, Color(0xCCF3E8FF)),
                                RoundedCornerShape(14.dp)
                            )
                            .clickable(enabled = !isRecalibratingTimeline) { onRecalibrateTimeline() }
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                            .testTag("recalibrate_timeline_button"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        if (isRecalibratingTimeline) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(15.dp),
                                strokeWidth = 2.dp,
                                color = Color.White
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Tüm Mesajlar Taranıyor...",
                                fontFamily = InterFontFamily,
                                color = Color.White,
                                fontSize = 12.2.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Update,
                                contentDescription = "Zaman Çizelgesini Hizala",
                                tint = Color.White,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(7.dp))
                            Text(
                                text = "Tüm Mesajlara Göre Zamanı Düzenle",
                                fontFamily = InterFontFamily,
                                color = Color.White,
                                fontSize = 12.2.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    AnimatedVisibility(visible = !recalibrationSummary.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(11.dp))
                                .background(Color(0x3310B981))
                                .border(BorderStroke(0.8.dp, Color(0x8834D399)), RoundedCornerShape(11.dp))
                                .padding(horizontal = 10.dp, vertical = 7.dp)
                                .testTag("recalibrate_timeline_result_banner")
                        ) {
                            Text(
                                text = recalibrationSummary.orEmpty(),
                                fontFamily = InterFontFamily,
                                color = Color(0xFFD1FAE5),
                                fontSize = 11.2.sp,
                                lineHeight = 15.5.sp
                            )
                        }
                    }
                }
            }

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                singleLine = true,
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = null,
                        tint = Color(0xFFD8B4FE),
                        modifier = Modifier.size(18.dp)
                    )
                },
                placeholder = {
                    Text(
                        text = "Anı, özet veya dönüm noktası ara...",
                        fontSize = 12.5.sp,
                        color = Color(0xFFBBA4E6)
                    )
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    focusedBorderColor = Color(0xFFD8B4FE),
                    unfocusedBorderColor = Color(0x55D8B4FE)
                ),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("memory_timeline_search_input")
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TimelineEntryCategory.values().forEach { cat ->
                    MorCamChipPill(
                        label = cat.labelTr,
                        selected = selectedCategory == cat,
                        onClick = { selectedCategory = cat }
                    )
                }
            }

            if (groups.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color(0x55190A30))
                        .border(BorderStroke(0.9.dp, Color(0x55C084FC)), RoundedCornerShape(18.dp))
                        .padding(20.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = null,
                            tint = Color(0xFFD8B4FE),
                            modifier = Modifier.size(24.dp)
                        )
                        Text(
                            text = if (searchQuery.isNotBlank()) "Aramanla eşleşen zaman çizelgesi kaydı yok."
                            else "Henüz zaman çizelgesine işlenmiş anı, özet veya dönüm noktası bulunmuyor. Sohbet ilerledikçe hikaye günleri burada otomatik birikecek.",
                            fontFamily = LiterarySerifFontFamily,
                            color = MorCamTokens.LavenderLight,
                            fontSize = 12.5.sp,
                            lineHeight = 18.sp
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 370.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    groups.forEach { group ->
                        item(key = "header_day_${group.storyDay}") {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(top = 4.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(
                                            Brush.linearGradient(listOf(Color(0xCC6D28D9), Color(0xAA4C1D95)))
                                        )
                                        .border(BorderStroke(0.9.dp, Color(0xAAE9D5FF)), RoundedCornerShape(999.dp))
                                        .padding(horizontal = 10.dp, vertical = 3.dp)
                                ) {
                                    Text(
                                        text = group.dayLabel,
                                        color = Color.White,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(1.dp)
                                        .background(Color(0x44D8B4FE))
                                )
                            }
                        }

                        items(group.entries, key = { it.id }) { entry ->
                            val accentColor = when {
                                entry.isBranchNode -> Color(0xFF34D399)
                                entry.category == TimelineEntryCategory.MILESTONE -> Color(0xFFFBBF24)
                                entry.category == TimelineEntryCategory.SUMMARY -> Color(0xFF60A5FA)
                                else -> Color(0xFFC084FC)
                            }
                            val entryIcon = when {
                                entry.isBranchNode -> Icons.AutoMirrored.Filled.CallSplit
                                entry.category == TimelineEntryCategory.MILESTONE -> Icons.Default.EmojiEvents
                                entry.category == TimelineEntryCategory.SUMMARY -> Icons.Default.Bookmark
                                else -> Icons.Default.HistoryEdu
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.Top
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier.padding(top = 6.dp, end = 10.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(10.dp)
                                            .clip(CircleShape)
                                            .background(accentColor)
                                    )
                                    Box(
                                        modifier = Modifier
                                            .width(1.5.dp)
                                            .height(48.dp)
                                            .background(accentColor.copy(alpha = 0.35f))
                                    )
                                }

                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(Color(0x701B0B36))
                                        .border(BorderStroke(0.85.dp, accentColor.copy(alpha = 0.48f)), RoundedCornerShape(16.dp))
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Row(
                                            modifier = Modifier.weight(1f),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                                        ) {
                                            Icon(
                                                imageVector = entryIcon,
                                                contentDescription = null,
                                                tint = accentColor,
                                                modifier = Modifier.size(14.dp)
                                            )
                                            Text(
                                                text = entry.title,
                                                color = Color.White,
                                                fontSize = 12.8.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        if (entry.badge.isNotBlank()) {
                                            Text(
                                                text = entry.badge,
                                                color = accentColor.copy(alpha = 0.92f),
                                                fontSize = 10.2.sp,
                                                fontWeight = FontWeight.Medium
                                            )
                                        }
                                    }

                                    Text(
                                        text = entry.detail,
                                        fontFamily = LiterarySerifFontFamily,
                                        color = Color(0xFFE9D5FF).copy(alpha = 0.90f),
                                        fontSize = 12.sp,
                                        lineHeight = 17.sp,
                                        maxLines = 4,
                                        overflow = TextOverflow.Ellipsis
                                    )

                                    if (entry.timestamp > 0L) {
                                        Text(
                                            text = timeFormat.format(Date(entry.timestamp)),
                                            color = Color(0xFFBBA4E6).copy(alpha = 0.72f),
                                            fontSize = 10.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            MorCamCapsuleButton(
                text = "Kapat",
                onClick = onDismiss,
                variant = MorCamButtonVariant.Secondary,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
