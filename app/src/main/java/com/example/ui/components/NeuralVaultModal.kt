@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.local.BotEntity
import com.example.ui.animation.cosmicFloatingLevitation
import com.example.ui.animation.cosmicStaggeredEnter
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.LiterarySerifFontFamily

@Composable
fun NeuralVaultModal(
    bot: BotEntity,
    viewModel: com.example.ui.viewmodel.EmochiViewModel? = null,
    onDismiss: () -> Unit,
    onSaveMemory: (BotEntity) -> Unit,
    onOpenMemoryTimeline: (() -> Unit)? = null
) {
    val isMemoryTimelineEnabled by com.example.util.AppFeatureFlags.memoryTimeline.collectAsStateWithLifecycle()
    var keyword by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("Bilgi (Core)") }
    var memoryText by remember { mutableStateOf("") }
    var searchQuery by remember { mutableStateOf("") }
    var showCategoryPicker by remember { mutableStateOf(false) }
    var categoryFilter by remember { mutableStateOf("Tümü") }

    var pinnedMemoryText by remember { mutableStateOf(bot.pinnedMemory) }
    var memoryNotesText by remember { mutableStateOf(bot.memoryNotes) }
    var storyNotesText by remember { mutableStateOf(bot.storyNotes) }

    val activeFactsFlow = remember(bot.id) { viewModel?.getActiveFactsFlow(bot.id) }
    val activeFacts by (activeFactsFlow ?: kotlinx.coroutines.flow.flowOf(emptyList())).collectAsStateWithLifecycle(initialValue = emptyList())

    val activeEventsFlow = remember(bot.id) { viewModel?.getActiveEventsFlow(bot.id) }
    val activeEvents by (activeEventsFlow ?: kotlinx.coroutines.flow.flowOf(emptyList())).collectAsStateWithLifecycle(initialValue = emptyList())

    val archivedMemories by (viewModel?.archivedMemories ?: kotlinx.coroutines.flow.flowOf(emptyList()))
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val entityRelations by (viewModel?.entityRelations ?: kotlinx.coroutines.flow.flowOf(emptyList()))
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val lastRagRouteMode by (viewModel?.lastRagRouteMode ?: kotlinx.coroutines.flow.flowOf(com.example.data.repository.MemoryEngine.RagRouteMode.HYBRID_FAST))
        .collectAsStateWithLifecycle(initialValue = com.example.data.repository.MemoryEngine.RagRouteMode.HYBRID_FAST)
    val hiddenRagCount by (viewModel?.hiddenRagCount ?: kotlinx.coroutines.flow.flowOf(0))
        .collectAsStateWithLifecycle(initialValue = 0)
    val hiddenRagFragments by (viewModel?.hiddenRagFragments ?: kotlinx.coroutines.flow.flowOf(emptyList()))
        .collectAsStateWithLifecycle(initialValue = emptyList())
    var showBackgroundAndColdArchive by remember { mutableStateOf(false) }

    LaunchedEffect(bot.id) {
        // Silent, zero-clutter automatic self-healing (no extra UI buttons needed)
        viewModel?.runSmartMemoryAndCastCleanup(bot.id)
    }

    LaunchedEffect(bot.id, activeFacts.size, activeEvents.size) {
        viewModel?.loadArchivedMemories(bot.id)
        viewModel?.loadEntityRelations(bot.id)
        viewModel?.loadHiddenRagCount(bot.id)
    }

    var editingFact by remember { mutableStateOf<com.example.data.local.MemoryFactEntity?>(null) }
    var editingEvent by remember { mutableStateOf<com.example.data.local.MemoryEventEntity?>(null) }
    var editingPinnedEntry by remember { mutableStateOf<Triple<String, String, String>?>(null) }

    // Visible Neural Vault shows ONLY user-pinned entries + truly important CORE/ARC facts;
    // transient/ephemeral/summary notes stay cleanly separated inside Hidden Background RAG!
    val visibleVaultFacts = remember(activeFacts) {
        activeFacts.filter { com.example.data.repository.MemoryEngine.isVisibleInNeuralVault(it) }
    }

    val memoriesList = remember(pinnedMemoryText) {
        val list = mutableListOf<Triple<String, String, String>>()

        if (pinnedMemoryText.isNotBlank()) {
            pinnedMemoryText.lines().filter { it.isNotBlank() }.forEach { line ->
                val parts = line.split(":::", limit = 3)
                if (parts.size >= 3) {
                    list.add(Triple(parts[0].trim(), parts[1].trim(), parts[2].trim()))
                } else if (parts.size == 2) {
                    list.add(Triple("BELLEK", "KALICI", parts[1].trim()))
                } else {
                    list.add(Triple("KALICI", "BİLGİ", line.trim()))
                }
            }
        }

        list
    }

    val filteredMemories = memoriesList.filter { (key, cat, body) ->
        val matchesCategory = categoryFilter == "Tümü" ||
            categoryFilter == "Sabit" ||
            cat.contains(categoryFilter, ignoreCase = true) ||
            (categoryFilter == "Bilgi (Core)" && (cat.contains("BİLGİ", ignoreCase = true) || cat.contains("CORE", ignoreCase = true)))
        val matchesSearch = searchQuery.isBlank() ||
            key.contains(searchQuery, ignoreCase = true) ||
            cat.contains(searchQuery, ignoreCase = true) ||
            body.contains(searchQuery, ignoreCase = true)
        matchesCategory && matchesSearch
    }

    val filteredFacts = visibleVaultFacts.filter { fact ->
        val matchesCategory = categoryFilter == "Tümü" ||
            categoryFilter == "Otomatik Bilgiler" ||
            categoryFilter.contains("Bilgi", ignoreCase = true)
        val matchesSearch = searchQuery.isBlank() ||
            fact.subject.contains(searchQuery, ignoreCase = true) ||
            fact.key.contains(searchQuery, ignoreCase = true) ||
            fact.value.contains(searchQuery, ignoreCase = true)
        matchesCategory && matchesSearch
    }

    val filteredEvents = activeEvents.filter { event ->
        val matchesCategory = categoryFilter == "Tümü" ||
            categoryFilter == "Anılar" ||
            categoryFilter.contains("Biyografi", ignoreCase = true) ||
            categoryFilter.contains("İlişki", ignoreCase = true)
        val searchable = com.example.data.repository.LivingMemoryCodec.toSearchableText(event.description)
        val matchesSearch = searchQuery.isBlank() || searchable.contains(searchQuery, ignoreCase = true)
        matchesCategory && matchesSearch
    }

    val filteredArchives = archivedMemories.filter { archive ->
        categoryFilter == "Arşiv" && (
            searchQuery.isBlank() ||
                archive.content.contains(searchQuery, ignoreCase = true) ||
                archive.archivedReason.contains(searchQuery, ignoreCase = true)
            )
    }

    val filteredRelations = entityRelations.filter { rel ->
        val matchesCategory = categoryFilter == "İlişki Ağı" || categoryFilter == "Tümü"
        val matchesSearch = searchQuery.isBlank() ||
            rel.sourceEntityName.contains(searchQuery, ignoreCase = true) ||
            rel.relationType.contains(searchQuery, ignoreCase = true) ||
            rel.targetEntityName.contains(searchQuery, ignoreCase = true)
        matchesCategory && matchesSearch
    }

    val totalSaved = memoriesList.size + visibleVaultFacts.size + activeEvents.size + entityRelations.size

    MorCamDialogShell(
        onDismissRequest = onDismiss,
        title = "Neural Vault • Bellek Mahzeni",
        subtitle = "$totalSaved çekirdek kayıt • $hiddenRagCount gizli RAG • ${archivedMemories.size} arşiv",
        icon = Icons.Default.Memory,
        maxWidthFraction = 0.94f
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 580.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Stats Badges Row + Live RAG Mode Badge + Hidden RAG Indicator
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MorCamChipPill(label = "$totalSaved Çekirdek", selected = true, onClick = {})
                MorCamChipPill(
                    label = "Gizli RAG • $hiddenRagCount",
                    selected = categoryFilter == "Gizli RAG",
                    onClick = {
                        categoryFilter = "Gizli RAG"
                        viewModel?.loadHiddenRagCount(bot.id)
                    },
                    modifier = Modifier.testTag("hidden_rag_count_badge")
                )
                MorCamChipPill(
                    label = lastRagRouteMode.badgeLabel,
                    selected = lastRagRouteMode != com.example.data.repository.MemoryEngine.RagRouteMode.HYBRID_FAST,
                    icon = Icons.Default.AutoAwesome,
                    onClick = {},
                    modifier = Modifier.testTag("rag_mode_badge")
                )
                if (isMemoryTimelineEnabled && onOpenMemoryTimeline != null) {
                    MorCamChipPill(
                        label = "⏳ Zaman Çizelgesi",
                        selected = true,
                        icon = Icons.Default.Timeline,
                        onClick = { onOpenMemoryTimeline() },
                        modifier = Modifier.testTag("open_memory_timeline_button")
                    )
                }
                if (entityRelations.isNotEmpty()) {
                    MorCamChipPill(
                        label = "${entityRelations.size} İlişki Ağı",
                        selected = categoryFilter == "İlişki Ağı",
                        onClick = { categoryFilter = "İlişki Ağı" },
                        modifier = Modifier.testTag("graph_relations_count_badge")
                    )
                }
                if (archivedMemories.isNotEmpty()) {
                    MorCamChipPill(
                        label = "${archivedMemories.size} Arşiv",
                        selected = categoryFilter == "Arşiv",
                        onClick = { categoryFilter = "Arşiv" },
                        modifier = Modifier.testTag("archive_count_badge")
                    )
                }
            }

            // Inject Memory Glass Card
            MorCamGlassCard(
                cornerRadius = 18.dp,
                highlighted = true,
                paddingHorizontal = 14.dp,
                paddingVertical = 14.dp
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = null,
                        tint = MorCamTokens.LavenderLight,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "YENİ BELLEK ENJEKTE ET",
                        fontFamily = InterFontFamily,
                        color = MorCamTokens.LavenderLight,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.8.sp
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    MorCamGlassTextField(
                        value = keyword,
                        onValueChange = { keyword = it },
                        placeholder = "Anahtar Kelime",
                        singleLine = true,
                        minHeight = 46.dp,
                        modifier = Modifier.weight(1f)
                    )

                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 46.dp)
                            .clip(RoundedCornerShape(24.dp))
                            .background(Brush.verticalGradient(listOf(MorCamTokens.FieldSurfaceTop, MorCamTokens.FieldSurfaceBottom)))
                            .border(BorderStroke(0.95.dp, MorCamTokens.SubtleRimGradient), RoundedCornerShape(24.dp))
                            .clickable { showCategoryPicker = true }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = category,
                            fontFamily = InterFontFamily,
                            color = MorCamTokens.SilverLavenderBright,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Icon(
                            imageVector = Icons.Default.ArrowDropDown,
                            contentDescription = "Kategori Seç",
                            tint = MorCamTokens.LavenderSoft,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                val quickPresets = listOf(
                    Triple("TAKMA İSİM", "Bilgi (Core)", "Kullanıcıya özel samimi bir unvan veya takma isimle hitap eder."),
                    Triple("GİZLİ DUYGU", "İlişki", "Kullanıcıya karşı derin bir çekim ve gizli bir bağlılık hisseder."),
                    Triple("GEÇMİŞ SIR", "Biyografi", "Geçmişte yaşadığı kırılma noktasını sadece kullanıcıya anlatmıştır."),
                    Triple("ÖZEL MEKAN", "Dünya/Mekan", "Yalnızca ikisinin bildiği gizli ve tenha bir buluşma noktaları vardır."),
                    Triple("YETİŞKİN RP", "İlişki", "Yetişkin etkileşimlerde filtresiz, tutkulu ve tabusuz bir yakınlık benimser."),
                    Triple("SADAKAT BAĞI", "İlişki", "Kullanıcıya koşulsuz sadakat gösterir ve onu her koşulda korur.")
                )

                Text(
                    text = "HAZIR ŞABLONLAR",
                    fontFamily = InterFontFamily,
                    color = MorCamTokens.LavenderMuted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.8.sp,
                    modifier = Modifier.padding(top = 10.dp, bottom = 6.dp)
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    quickPresets.forEach { (presetKey, presetCat, presetDesc) ->
                        MorCamChipPill(
                            label = presetKey,
                            selected = keyword.equals(presetKey, ignoreCase = true),
                            icon = Icons.Default.AutoAwesome,
                            onClick = {
                                keyword = presetKey
                                category = presetCat
                                memoryText = presetDesc
                            }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                MorCamGlassTextField(
                    value = memoryText,
                    onValueChange = { memoryText = it },
                    placeholder = "Karakter neyi hatırlamalı? (Örn: En sevdiği yemek makarnadır.)",
                    singleLine = false,
                    minHeight = 82.dp
                )

                Spacer(modifier = Modifier.height(12.dp))

                MorCamCapsuleButton(
                    text = "Belleği Kaydet",
                    onClick = {
                        if (memoryText.isNotBlank()) {
                            val keyTag = keyword.ifBlank { "BELLEK" }.uppercase()
                            val catTag = category.ifBlank { "BİLGİ (CORE)" }.uppercase()
                            val newEntry = "$keyTag ::: $catTag ::: ${memoryText.trim()}"
                            val newPinned = if (pinnedMemoryText.isBlank()) newEntry else "$pinnedMemoryText\n$newEntry"
                            pinnedMemoryText = newPinned
                            onSaveMemory(bot.copy(pinnedMemory = newPinned))
                            keyword = ""
                            memoryText = ""
                        }
                    },
                    enabled = memoryText.isNotBlank(),
                    variant = MorCamButtonVariant.Primary,
                    icon = Icons.Default.Add,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // Category Filter Chips (including İlişki Ağı, Gizli RAG & Arşiv tabs)
            val presetCategories = listOf("Tümü", "İlişki Ağı", "Anılar", "Otomatik Bilgiler", "Gizli RAG", "Arşiv", "Sabit", "İlişki", "Dünya/Mekan")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                presetCategories.forEach { cat ->
                    val chipLabel = when {
                        cat == "Gizli RAG" && hiddenRagCount > 0 -> "Gizli RAG ($hiddenRagCount)"
                        cat == "Arşiv" && archivedMemories.isNotEmpty() -> "Arşiv (${archivedMemories.size})"
                        cat == "İlişki Ağı" && entityRelations.isNotEmpty() -> "İlişki Ağı (${entityRelations.size})"
                        else -> cat
                    }
                    MorCamChipPill(
                        label = chipLabel,
                        selected = categoryFilter == cat,
                        onClick = {
                            categoryFilter = cat
                            when (cat) {
                                "Arşiv" -> viewModel?.loadArchivedMemories(bot.id)
                                "İlişki Ağı" -> viewModel?.loadEntityRelations(bot.id)
                                "Gizli RAG" -> viewModel?.loadHiddenRagCount(bot.id)
                            }
                        },
                        modifier = when (cat) {
                            "Arşiv" -> Modifier.testTag("vault_tab_archive")
                            "İlişki Ağı" -> Modifier.testTag("vault_tab_knowledge_graph")
                            "Gizli RAG" -> Modifier.testTag("vault_tab_hidden_rag")
                            else -> Modifier
                        }
                    )
                }
            }

            // Search Bar
            MorCamGlassTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = when (categoryFilter) {
                    "Arşiv" -> "Arşivde ara..."
                    "İlişki Ağı" -> "İlişki ağında ara (ör. Aiden, kardeşi)..."
                    "Gizli RAG" -> "Arka plan RAG kayıtlarında ara..."
                    else -> "Hafızada ara..."
                },
                leadingIcon = Icons.Default.Search,
                trailingContent = if (searchQuery.isNotEmpty()) {
                    {
                        MorCamCircleIconButton(
                            icon = Icons.Default.Close,
                            contentDescription = "Temizle",
                            onClick = { searchQuery = "" },
                            size = 36.dp
                        )
                    }
                } else null
            )

            // Saved Memory List Cards (or Gizli RAG / Arşiv / İlişki Ağı List)
            val isArchiveTab = categoryFilter == "Arşiv"
            val isGraphTab = categoryFilter == "İlişki Ağı"
            val isHiddenRagTab = categoryFilter == "Gizli RAG"
            val filteredHiddenRag = remember(hiddenRagFragments, searchQuery) {
                if (searchQuery.isBlank()) hiddenRagFragments
                else hiddenRagFragments.filter { it.content.contains(searchQuery, ignoreCase = true) }
            }
            val totalItemsCount = when {
                isArchiveTab -> filteredArchives.size
                isGraphTab -> filteredRelations.size
                isHiddenRagTab -> filteredHiddenRag.size
                else -> filteredMemories.size + filteredFacts.size + filteredEvents.size + filteredRelations.size
            }
            if (totalItemsCount == 0) {
                MorCamGlassCard(
                    cornerRadius = 16.dp,
                    paddingHorizontal = 16.dp,
                    paddingVertical = 22.dp,
                    modifier = Modifier.cosmicFloatingLevitation(amplitudeDp = 3.dp, durationMs = 2800)
                ) {
                    Text(
                        text = when {
                            isArchiveTab -> "Arşivlenmiş eski bellek kaydı bulunmuyor."
                            isGraphTab -> "Henüz öğrenilmiş Bilgi Grafiği ilişkisi yok."
                            else -> "Henüz enjekte edilmiş veya öğrenilmiş bellek yok."
                        },
                        fontFamily = InterFontFamily,
                        color = MorCamTokens.LavenderMuted,
                        fontSize = 12.5.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            } else if (isGraphTab) {
                filteredRelations.forEachIndexed { idx, rel ->
                    MorCamGlassCard(
                        cornerRadius = 16.dp,
                        modifier = Modifier.cosmicStaggeredEnter(index = idx, key = "rel_tab_${rel.id}")
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${rel.sourceEntityName}  ⟶  ${rel.targetEntityName}",
                                    fontFamily = LiterarySerifFontFamily,
                                    color = MorCamTokens.SilverLavenderBright,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(modifier = Modifier.height(5.dp))
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(Color(0x458B5CF6))
                                        .border(0.75.dp, MorCamTokens.RimGradient, RoundedCornerShape(50))
                                        .padding(horizontal = 9.dp, vertical = 2.5.dp)
                                ) {
                                    Text(
                                        text = rel.relationType,
                                        fontFamily = InterFontFamily,
                                        color = MorCamTokens.LavenderLight,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                            MorCamCircleIconButton(
                                icon = Icons.Default.Delete,
                                contentDescription = "İlişkiyi Sil",
                                onClick = { viewModel?.deleteEntityRelation(bot.id, rel.id) },
                                size = 48.dp,
                                isDestructive = true,
                                modifier = Modifier.testTag("delete_relation_${rel.id}")
                            )
                        }
                    }
                }
            } else if (isArchiveTab) {
                filteredArchives.forEachIndexed { idx, archive ->
                    val reasonLabel = when (archive.archivedReason) {
                        "ai_updated" -> "AI Güncelledi"
                        "ai_deleted" -> "AI Arşivledi"
                        "natural_decay_ttl" -> "Doğal Unutma"
                        "user_double_correction" -> "Çift Düzeltme"
                        "living_memory_enriched" -> "Anı Zenginleştirildi"
                        else -> "Arşivlendi"
                    }
                    val typeLabel = if (archive.memoryType.equals("event", ignoreCase = true)) "ANILAR" else "BİLGİ"
                    val displayBody = remember(archive.id, archive.content, archive.memoryType) {
                        if (archive.memoryType.equals("event", ignoreCase = true)) {
                            val parsed = com.example.data.repository.LivingMemoryCodec.parse(archive.content, 80)
                            if (parsed.isStructured) {
                                buildString {
                                    if (parsed.title.isNotBlank()) append("${parsed.title} — ")
                                    append(parsed.narrative)
                                }
                            } else archive.content
                        } else {
                            archive.content
                        }
                    }
                    MorCamGlassCard(
                        cornerRadius = 16.dp,
                        modifier = Modifier.cosmicStaggeredEnter(index = idx, key = "arch_${archive.id}")
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "$typeLabel · $reasonLabel",
                                fontFamily = LiterarySerifFontFamily,
                                color = MorCamTokens.SilverLavenderBright,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(Color(0x456D28D9))
                                    .border(0.7.dp, MorCamTokens.SubtleRimGradient, RoundedCornerShape(50))
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = reasonLabel,
                                    fontFamily = InterFontFamily,
                                    color = MorCamTokens.LavenderLight,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = displayBody,
                            fontFamily = InterFontFamily,
                            color = MorCamTokens.LavenderLight,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            MorCamCapsuleButton(
                                text = "Geri Yükle",
                                onClick = { viewModel?.restoreArchivedMemory(bot.id, archive) },
                                variant = MorCamButtonVariant.Secondary,
                                icon = Icons.Default.Restore,
                                modifier = Modifier.testTag("restore_archive_${archive.id}")
                            )
                        }
                    }
                }
            } else if (isHiddenRagTab) {
                filteredHiddenRag.forEachIndexed { idx, frag ->
                    MorCamGlassCard(
                        cornerRadius = 16.dp,
                        modifier = Modifier.cosmicStaggeredEnter(index = idx, key = "rag_tab_${frag.id}")
                    ) {
                        Text(
                            text = "Arka Plan RAG Kaydı",
                            fontFamily = InterFontFamily,
                            color = MorCamTokens.LavenderSoft,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = frag.content,
                            fontFamily = LiterarySerifFontFamily,
                            color = MorCamTokens.SilverLavenderBright,
                            fontSize = 12.2.sp,
                            lineHeight = 17.sp
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            MorCamCapsuleButton(
                                text = "Vault'a Taşı",
                                onClick = { viewModel?.promoteHiddenRagFragmentToVault(bot.id, frag) },
                                variant = MorCamButtonVariant.Primary,
                                icon = Icons.Default.Star,
                                modifier = Modifier.testTag("rag_tab_promote_${frag.id}")
                            )
                            MorCamCircleIconButton(
                                icon = Icons.Default.Delete,
                                contentDescription = "Gizli Kaydı Sil",
                                onClick = { viewModel?.deleteHiddenRagFragment(bot.id, frag.id) },
                                size = 38.dp,
                                isDestructive = true,
                                modifier = Modifier.testTag("rag_tab_delete_${frag.id}")
                            )
                        }
                    }
                }
            } else {
                // 1. Manual Injected Memories (stacked title above category pill, clean bullet formatting, edit + delete)
                filteredMemories.forEachIndexed { idx, entry ->
                    val (keyTag, catTag, bodyText) = entry
                    val formattedBody = remember(bodyText) {
                        bodyText.replace(":::", "\n• ").trim()
                    }
                    MorCamGlassCard(
                        cornerRadius = 16.dp,
                        modifier = Modifier.cosmicStaggeredEnter(index = idx, key = "mem_${categoryFilter}_${keyTag}_$idx")
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Text(
                                text = com.example.data.repository.MemoryEngine.humanizeTurkishTitle(keyTag),
                                fontFamily = LiterarySerifFontFamily,
                                color = MorCamTokens.SilverLavenderBright,
                                fontSize = 13.2.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(Color(0x45A855F7))
                                    .border(0.7.dp, MorCamTokens.SubtleRimGradient, RoundedCornerShape(50))
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = com.example.data.repository.MemoryEngine.humanizeTurkishTitle(catTag),
                                    fontFamily = InterFontFamily,
                                    color = MorCamTokens.LavenderLight,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = formattedBody,
                            fontFamily = InterFontFamily,
                            color = MorCamTokens.LavenderLight,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            MorCamCircleIconButton(
                                icon = Icons.Default.Edit,
                                contentDescription = "Sabit Belleği Düzenle",
                                onClick = { editingPinnedEntry = entry },
                                size = 36.dp,
                                modifier = Modifier.testTag("edit_pinned_memory_$idx")
                            )
                            MorCamCircleIconButton(
                                icon = Icons.Default.Delete,
                                contentDescription = "Sil",
                                onClick = {
                                    val lines = pinnedMemoryText.lines().toMutableList()
                                    val targetLine = "$keyTag ::: $catTag ::: $bodyText"
                                    if (!lines.remove(targetLine)) {
                                        lines.removeAll { it.trim() == bodyText.trim() || it.contains(bodyText.trim()) }
                                    }
                                    val updated = lines.joinToString("\n")
                                    pinnedMemoryText = updated
                                    onSaveMemory(bot.copy(pinnedMemory = updated))
                                },
                                size = 36.dp,
                                isDestructive = true,
                                modifier = Modifier.testTag("delete_pinned_memory_$idx")
                            )
                        }
                    }
                }

                // 2. Automatic Neural Vault Facts (zero #ID, humanized Turkish keys, clean lock pill)
                filteredFacts.forEachIndexed { idx, fact ->
                    val lifecycle = remember(fact.id, fact.confidence) {
                        com.example.data.repository.MemoryLifecycleCodec.parse(fact.confidence)
                    }
                    val remainingDays = com.example.data.repository.MemoryLifecycleCodec.remainingDays(
                        lifecycle,
                        bot.storyDayCounter
                    )
                    val cleanTitle = remember(fact.subject, fact.key) {
                        val subjectLabel = fact.subject.trim().ifBlank { "Genel" }
                        val keyLabel = com.example.data.repository.MemoryEngine.humanizeTurkishTitle(fact.key)
                        "$subjectLabel · $keyLabel"
                    }
                    MorCamGlassCard(
                        cornerRadius = 16.dp,
                        modifier = Modifier.cosmicStaggeredEnter(index = idx + filteredMemories.size, key = "fact_${categoryFilter}_${fact.id}")
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = cleanTitle,
                                fontFamily = LiterarySerifFontFamily,
                                color = MorCamTokens.SilverLavenderBright,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            if (fact.userCorrected) {
                                Spacer(modifier = Modifier.width(6.dp))
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(Color(0x55A855F7))
                                        .border(0.7.dp, MorCamTokens.RimGradient, RoundedCornerShape(50))
                                        .padding(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = "★ Kilitli",
                                        fontFamily = InterFontFamily,
                                        color = MorCamTokens.SilverLavenderBright,
                                        fontSize = 9.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                        if (!fact.userCorrected && lifecycle.tier == com.example.data.repository.MemoryTier.EPHEMERAL) {
                            Spacer(modifier = Modifier.height(5.dp))
                            val ephemeralLabel = if (remainingDays > 0L) {
                                "⏳ Geçici · $remainingDays gün kaldı"
                            } else {
                                "⏳ Geçici"
                            }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(Color(0x38D97706))
                                    .border(0.7.dp, Color(0x88FCD34D), RoundedCornerShape(50))
                                    .padding(horizontal = 9.dp, vertical = 2.5.dp)
                            ) {
                                Text(
                                    text = ephemeralLabel,
                                    fontFamily = InterFontFamily,
                                    color = Color(0xFFFEF3C7),
                                    fontSize = 9.8.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        } else if (!fact.userCorrected && lifecycle.tier == com.example.data.repository.MemoryTier.ARC) {
                            Spacer(modifier = Modifier.height(5.dp))
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(Color(0x458B5CF6))
                                    .border(0.7.dp, Color(0x88C4B5FD), RoundedCornerShape(50))
                                    .padding(horizontal = 9.dp, vertical = 2.5.dp)
                            ) {
                                Text(
                                    text = "◈ Aktif Ark",
                                    fontFamily = InterFontFamily,
                                    color = Color(0xFFEDE9FE),
                                    fontSize = 9.8.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = fact.value,
                            fontFamily = InterFontFamily,
                            color = MorCamTokens.LavenderLight,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            MorCamCircleIconButton(
                                icon = if (fact.userCorrected) Icons.Default.Star else Icons.Outlined.StarBorder,
                                contentDescription = if (fact.userCorrected) "Kilidi Kaldır" else "AI Düzenlemesine Karşı Kilitle",
                                onClick = { viewModel?.toggleMemoryFactLock(fact) },
                                size = 34.dp,
                                isActive = fact.userCorrected,
                                modifier = Modifier.testTag("lock_fact_${fact.id}")
                            )
                            MorCamCircleIconButton(
                                icon = Icons.Default.Edit,
                                contentDescription = "Düzenle",
                                onClick = { editingFact = fact },
                                size = 34.dp,
                                modifier = Modifier.testTag("edit_fact_${fact.id}")
                            )
                            MorCamCircleIconButton(
                                icon = Icons.Default.Delete,
                                contentDescription = "Sil",
                                onClick = { viewModel?.deleteMemoryFact(fact.id) },
                                size = 34.dp,
                                isDestructive = true,
                                modifier = Modifier.testTag("delete_fact_${fact.id}")
                            )
                        }
                    }
                }

                // 3. Multi-POV Living Memories ("Yaşanan Anılar") with proper Turkish genitive harmony
                filteredEvents.forEachIndexed { idx, event ->
                    val living = remember(event.id, event.description) {
                        com.example.data.repository.LivingMemoryCodec.parse(event.description, event.importanceScore)
                    }
                    MorCamGlassCard(
                        cornerRadius = 16.dp,
                        modifier = Modifier.cosmicStaggeredEnter(index = idx + filteredMemories.size + filteredFacts.size, key = "evt_${categoryFilter}_${event.id}")
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (living.isStructured) {
                                    "✦ ${com.example.data.repository.MemoryEngine.formatTurkishGenitive(living.povCharacter)} Gözünden"
                                } else {
                                    "✦ Yaşanan Anı"
                                },
                                fontFamily = InterFontFamily,
                                color = Color(0xFFD8B4FE),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(Color(0x559333EA))
                                    .border(0.7.dp, MorCamTokens.RimGradient, RoundedCornerShape(50))
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = if (living.isStructured) {
                                        "★ ${living.salience}/10" + if (living.emotionTag.isNotBlank()) " • ${living.emotionTag}" else ""
                                    } else "Anı Kaydı",
                                    fontFamily = InterFontFamily,
                                    color = MorCamTokens.SilverLavenderBright,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                        if (living.isStructured && living.title.isNotBlank()) {
                            Spacer(modifier = Modifier.height(5.dp))
                            Text(
                                text = living.title,
                                fontFamily = LiterarySerifFontFamily,
                                color = MorCamTokens.SilverLavenderBright,
                                fontSize = 13.8.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = living.narrative,
                            fontFamily = LiterarySerifFontFamily,
                            color = MorCamTokens.LavenderLight,
                            fontSize = 12.2.sp,
                            lineHeight = 17.5.sp
                        )
                        if (living.innerThought.isNotBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0x2E6D28D9))
                                    .border(0.7.dp, Color(0x66C4B5FD), RoundedCornerShape(10.dp))
                                    .padding(horizontal = 10.dp, vertical = 7.dp)
                            ) {
                                Text(
                                    text = "💭 Söylenmemiş İç Düşünce: \"${living.innerThought}\"",
                                    fontFamily = LiterarySerifFontFamily,
                                    fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                                    color = Color(0xFFF3E8FF),
                                    fontSize = 11.5.sp,
                                    lineHeight = 16.sp
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            MorCamCircleIconButton(
                                icon = Icons.Default.Edit,
                                contentDescription = "Düzenle",
                                onClick = { editingEvent = event },
                                size = 34.dp
                            )
                            MorCamCircleIconButton(
                                icon = Icons.Default.Delete,
                                contentDescription = "Sil",
                                onClick = { viewModel?.deleteMemoryEvent(event.id) },
                                size = 34.dp,
                                isDestructive = true
                            )
                        }
                    }
                }

                // 4. Knowledge Graph Relations in "Tümü" overview
                if (categoryFilter == "Tümü" && filteredRelations.isNotEmpty()) {
                    filteredRelations.forEachIndexed { idx, rel ->
                        MorCamGlassCard(
                            cornerRadius = 16.dp,
                            modifier = Modifier.cosmicStaggeredEnter(index = idx, key = "rel_all_${rel.id}")
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "🕸️ ${rel.sourceEntityName} • ${rel.relationType} → ${rel.targetEntityName}",
                                        fontFamily = LiterarySerifFontFamily,
                                        color = MorCamTokens.SilverLavenderBright,
                                        fontSize = 12.8.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                                MorCamCircleIconButton(
                                    icon = Icons.Default.Delete,
                                    contentDescription = "İlişkiyi Sil",
                                    onClick = { viewModel?.deleteEntityRelation(bot.id, rel.id) },
                                    size = 48.dp,
                                    isDestructive = true,
                                    modifier = Modifier.testTag("delete_relation_all_${rel.id}")
                                )
                            }
                        }
                    }
                }

                // Section 1.5: Collapsible L2 Hidden Background RAG + L3 Cold Archive Drawer (clean by default)
                val backgroundArchiveTotal = hiddenRagFragments.size + archivedMemories.size
                if (backgroundArchiveTotal > 0) {
                    Spacer(modifier = Modifier.height(6.dp))
                    MorCamGlassCard(
                        cornerRadius = 16.dp,
                        highlighted = showBackgroundAndColdArchive,
                        paddingHorizontal = 12.dp,
                        paddingVertical = 10.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("background_cold_archive_section")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showBackgroundAndColdArchive = !showBackgroundAndColdArchive }
                                .padding(vertical = 4.dp)
                                .testTag("background_cold_archive_toggle"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Arka Plan & Soğuk Arşiv ($backgroundArchiveTotal kayıt)",
                                    fontFamily = InterFontFamily,
                                    color = MorCamTokens.LavenderLight,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "${hiddenRagFragments.size} gizli RAG • ${archivedMemories.size} soğuk arşiv (ana listeyi kirletmez)",
                                    fontFamily = LiterarySerifFontFamily,
                                    color = MorCamTokens.LavenderSoft,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Icon(
                                imageVector = if (showBackgroundAndColdArchive) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                contentDescription = if (showBackgroundAndColdArchive) "Daralt" else "Genişlet",
                                tint = MorCamTokens.LavenderLight,
                                modifier = Modifier.size(22.dp)
                            )
                        }

                        if (showBackgroundAndColdArchive) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (hiddenRagFragments.isNotEmpty()) {
                                    Text(
                                        text = "GİZLİ ARKA PLAN RAG (${hiddenRagFragments.size})",
                                        fontFamily = InterFontFamily,
                                        color = MorCamTokens.LavenderSoft,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        letterSpacing = 0.6.sp
                                    )
                                    hiddenRagFragments.take(25).forEach { frag ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(Color(0x3D1C0F33))
                                                .border(
                                                    width = 1.dp,
                                                    color = Color(0x44A855F7),
                                                    shape = RoundedCornerShape(12.dp)
                                                )
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = frag.content,
                                                    fontFamily = LiterarySerifFontFamily,
                                                    color = MorCamTokens.SilverLavenderBright,
                                                    fontSize = 12.sp,
                                                    maxLines = 3,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            MorCamCircleIconButton(
                                                icon = Icons.Default.Star,
                                                contentDescription = "Vault'a Taşı (Önemli Yap)",
                                                onClick = { viewModel?.promoteHiddenRagFragmentToVault(bot.id, frag) },
                                                size = 48.dp,
                                                modifier = Modifier.testTag("promote_rag_fragment_${frag.id}")
                                            )
                                            MorCamCircleIconButton(
                                                icon = Icons.Default.Delete,
                                                contentDescription = "Gizli Kaydı Sil",
                                                onClick = { viewModel?.deleteHiddenRagFragment(bot.id, frag.id) },
                                                size = 48.dp,
                                                isDestructive = true,
                                                modifier = Modifier.testTag("delete_rag_fragment_${frag.id}")
                                            )
                                        }
                                    }
                                }

                                if (archivedMemories.isNotEmpty()) {
                                    Text(
                                        text = "SOĞUK ARŞİV (${archivedMemories.size})",
                                        fontFamily = InterFontFamily,
                                        color = MorCamTokens.LavenderSoft,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        letterSpacing = 0.6.sp
                                    )
                                    archivedMemories.take(25).forEach { arch ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(Color(0x331C0F33))
                                                .border(
                                                    width = 1.dp,
                                                    color = Color(0x44A855F7),
                                                    shape = RoundedCornerShape(12.dp)
                                                )
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = arch.content,
                                                    fontFamily = LiterarySerifFontFamily,
                                                    color = MorCamTokens.SilverLavenderBright.copy(alpha = 0.9f),
                                                    fontSize = 12.sp,
                                                    maxLines = 3,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            MorCamCircleIconButton(
                                                icon = Icons.Default.Restore,
                                                contentDescription = "Vault'a Taşı (Geri Yükle)",
                                                onClick = { viewModel?.restoreArchivedMemory(bot.id, arch) },
                                                size = 48.dp,
                                                modifier = Modifier.testTag("restore_cold_archive_${arch.id}")
                                            )
                                            MorCamCircleIconButton(
                                                icon = Icons.Default.Delete,
                                                contentDescription = "Arşiv Kaydını Sil",
                                                onClick = { viewModel?.deleteArchivedMemoryRecord(bot.id, arch.id) },
                                                size = 48.dp,
                                                isDestructive = true,
                                                modifier = Modifier.testTag("delete_cold_archive_${arch.id}")
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (activeFacts.isNotEmpty() || activeEvents.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    MorCamCapsuleButton(
                        text = "Otomatik Bellekleri Temizle",
                        onClick = { viewModel?.clearAllAutoMemories(bot.id) },
                        variant = MorCamButtonVariant.Destructive,
                        icon = Icons.Default.DeleteSweep,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }

    if (editingFact != null) {
        val fact = editingFact!!
        var editSubject by remember(fact) { mutableStateOf(fact.subject) }
        var editKey by remember(fact) { mutableStateOf(fact.key) }
        var editValue by remember(fact) { mutableStateOf(fact.value) }

        MorCamDialogShell(
            onDismissRequest = { editingFact = null },
            title = "Otomatik Bilgiyi Düzenle",
            subtitle = "Karakterin öğrendiği bilgi kaydını güncelle",
            icon = Icons.Default.Edit
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Konu / Özne", fontFamily = LiterarySerifFontFamily, color = MorCamTokens.LavenderSoft, fontSize = 12.sp)
                MorCamGlassTextField(
                    value = editSubject,
                    onValueChange = { editSubject = it },
                    placeholder = "Örn: Kullanıcı"
                )
                Text("Anahtar", fontFamily = LiterarySerifFontFamily, color = MorCamTokens.LavenderSoft, fontSize = 12.sp)
                MorCamGlassTextField(
                    value = editKey,
                    onValueChange = { editKey = it },
                    placeholder = "Örn: En sevdiği renk"
                )
                Text("Değer / İçerik", fontFamily = LiterarySerifFontFamily, color = MorCamTokens.LavenderSoft, fontSize = 12.sp)
                MorCamGlassTextField(
                    value = editValue,
                    onValueChange = { editValue = it },
                    placeholder = "Örn: Lavanta",
                    singleLine = false,
                    minHeight = 68.dp
                )
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MorCamCapsuleButton(
                        text = "İptal",
                        onClick = { editingFact = null },
                        variant = MorCamButtonVariant.Secondary,
                        modifier = Modifier.weight(1f)
                    )
                    MorCamCapsuleButton(
                        text = "Kaydet",
                        onClick = {
                            viewModel?.updateMemoryFact(
                                fact.copy(
                                    subject = editSubject.trim(),
                                    key = editKey.trim(),
                                    value = editValue.trim(),
                                    lastConfirmedAt = System.currentTimeMillis()
                                )
                            )
                            editingFact = null
                        },
                        variant = MorCamButtonVariant.Primary,
                        modifier = Modifier.weight(1.1f)
                    )
                }
            }
        }
    }

    if (editingEvent != null) {
        val event = editingEvent!!
        val parsed = remember(event) {
            com.example.data.repository.LivingMemoryCodec.parse(event.description, event.importanceScore)
        }
        var editPov by remember(event) { mutableStateOf(parsed.povCharacter.ifBlank { bot.aiName.ifBlank { "Karakter" } }) }
        var editTitle by remember(event) { mutableStateOf(parsed.title.ifBlank { "Unutulmaz An" }) }
        var editNarrative by remember(event) { mutableStateOf(parsed.narrative) }
        var editInner by remember(event) { mutableStateOf(parsed.innerThought) }

        MorCamDialogShell(
            onDismissRequest = { editingEvent = null },
            title = "Yaşanan Anıyı Düzenle",
            subtitle = "Anlatıcı bakış açısını, anıyı ve iç sesi güncelle",
            icon = Icons.Default.Edit
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Anlatıcı Karakter (POV)", fontFamily = LiterarySerifFontFamily, color = MorCamTokens.LavenderSoft, fontSize = 12.sp)
                MorCamGlassTextField(
                    value = editPov,
                    onValueChange = { editPov = it },
                    placeholder = "Örn: Natasha, Aiden..."
                )
                Text("Anı Başlığı", fontFamily = LiterarySerifFontFamily, color = MorCamTokens.LavenderSoft, fontSize = 12.sp)
                MorCamGlassTextField(
                    value = editTitle,
                    onValueChange = { editTitle = it },
                    placeholder = "Örn: Çatıda İlk Güven"
                )
                Text("Anı Anlatımı (Birinci Tekil Şahıs)", fontFamily = LiterarySerifFontFamily, color = MorCamTokens.LavenderSoft, fontSize = 12.sp)
                MorCamGlassTextField(
                    value = editNarrative,
                    onValueChange = { editNarrative = it },
                    placeholder = "Olayı yaşamış gibi anlat...",
                    singleLine = false,
                    minHeight = 82.dp
                )
                Text("💭 Söylenmemiş İç Düşünce", fontFamily = LiterarySerifFontFamily, color = MorCamTokens.LavenderSoft, fontSize = 12.sp)
                MorCamGlassTextField(
                    value = editInner,
                    onValueChange = { editInner = it },
                    placeholder = "Dışa vurulmamış gizli hisler...",
                    singleLine = false,
                    minHeight = 62.dp
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MorCamCapsuleButton(
                        text = "İptal",
                        onClick = { editingEvent = null },
                        variant = MorCamButtonVariant.Secondary,
                        modifier = Modifier.weight(1f)
                    )
                    MorCamCapsuleButton(
                        text = "Kaydet",
                        onClick = {
                            val newEncoded = if (parsed.isStructured || editInner.isNotBlank() || editPov.isNotBlank()) {
                                com.example.data.repository.LivingMemoryCodec.encode(
                                    povCharacter = editPov.trim(),
                                    title = editTitle.trim(),
                                    emotionTag = parsed.emotionTag.ifBlank { "Derin Etki" },
                                    salience = parsed.salience.coerceIn(7, 10),
                                    narrative = editNarrative.trim(),
                                    innerThought = editInner.trim()
                                )
                            } else {
                                editNarrative.trim()
                            }
                            viewModel?.updateMemoryEvent(
                                event.copy(
                                    description = newEncoded,
                                    timestamp = System.currentTimeMillis()
                                )
                            )
                            editingEvent = null
                        },
                        variant = MorCamButtonVariant.Primary,
                        modifier = Modifier.weight(1.1f)
                    )
                }
            }
        }
    }

    if (editingPinnedEntry != null) {
        val original = editingPinnedEntry!!
        var editKey by remember(original) { mutableStateOf(original.first) }
        var editCat by remember(original) { mutableStateOf(original.second) }
        var editBody by remember(original) { mutableStateOf(original.third) }

        MorCamDialogShell(
            onDismissRequest = { editingPinnedEntry = null },
            title = "Sabit Belleği Düzenle",
            subtitle = "Kalıcı hafıza kaydının başlığını ve içeriğini güncelle",
            icon = Icons.Default.Edit
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Başlık / Anahtar", fontFamily = LiterarySerifFontFamily, color = MorCamTokens.LavenderSoft, fontSize = 12.sp)
                MorCamGlassTextField(
                    value = editKey,
                    onValueChange = { editKey = it },
                    placeholder = "Örn: Takma İsim"
                )
                Text("Kategori", fontFamily = LiterarySerifFontFamily, color = MorCamTokens.LavenderSoft, fontSize = 12.sp)
                MorCamGlassTextField(
                    value = editCat,
                    onValueChange = { editCat = it },
                    placeholder = "Örn: Bilgi (Core)"
                )
                Text("İçerik", fontFamily = LiterarySerifFontFamily, color = MorCamTokens.LavenderSoft, fontSize = 12.sp)
                MorCamGlassTextField(
                    value = editBody,
                    onValueChange = { editBody = it },
                    placeholder = "Hatırlanması gereken detay...",
                    singleLine = false,
                    minHeight = 82.dp
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MorCamCapsuleButton(
                        text = "İptal",
                        onClick = { editingPinnedEntry = null },
                        variant = MorCamButtonVariant.Secondary,
                        modifier = Modifier.weight(1f)
                    )
                    MorCamCapsuleButton(
                        text = "Kaydet",
                        onClick = {
                            if (editBody.isNotBlank()) {
                                val oldLine = "${original.first} ::: ${original.second} ::: ${original.third}"
                                val newLine = "${editKey.trim().ifBlank { "BELLEK" }} ::: ${editCat.trim().ifBlank { "BİLGİ (CORE)" }} ::: ${editBody.trim()}"
                                val lines = pinnedMemoryText.lines().toMutableList()
                                val idx = lines.indexOfFirst { it.trim() == oldLine.trim() || it.trim() == original.third.trim() }
                                if (idx >= 0) {
                                    lines[idx] = newLine
                                } else {
                                    lines.add(newLine)
                                }
                                val updated = lines.filter { it.isNotBlank() }.joinToString("\n")
                                pinnedMemoryText = updated
                                onSaveMemory(bot.copy(pinnedMemory = updated))
                            }
                            editingPinnedEntry = null
                        },
                        variant = MorCamButtonVariant.Primary,
                        modifier = Modifier.weight(1.1f)
                    )
                }
            }
        }
    }

    if (showCategoryPicker) {
        val pickerCategories = listOf(
            "Bilgi (Core)",
            "Biyografi",
            "İlişki",
            "Dünya/Mekan"
        )
        MorCamDialogShell(
            onDismissRequest = { showCategoryPicker = false },
            title = "Bellek Kategorisi Seç",
            subtitle = "Yeni kaydın sınıflandırmasını belirle",
            icon = Icons.Default.Memory
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                pickerCategories.forEach { cat ->
                    MorCamOptionRow(
                        title = cat,
                        selected = category == cat,
                        onClick = {
                            category = cat
                            showCategoryPicker = false
                        }
                    )
                }
            }
        }
    }
}
