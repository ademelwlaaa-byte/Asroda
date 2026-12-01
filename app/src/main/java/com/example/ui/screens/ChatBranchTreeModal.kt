package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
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
import com.example.ui.theme.LiterarySerifFontFamily
import com.example.ui.components.MorCamButtonVariant
import com.example.ui.components.MorCamCapsuleButton
import com.example.ui.components.MorCamDialogShell
import com.example.ui.components.MorCamTokens
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * AAA Parallel Timelines / Branch Tree Modal in Mor Cam style.
 * Displays the root timeline and every forked child branch with tree connectors,
 * active badge, branch point preview, message count, rename, delete, and instant switch.
 */
@Composable
fun ChatBranchTreeModal(
    activeBotId: String,
    branchFamily: List<BotEntity>,
    messageCounts: Map<String, Int>,
    onDismiss: () -> Unit,
    onSwitchBranch: (String) -> Unit,
    onRenameBranch: (botId: String, newLabel: String) -> Unit,
    onDeleteBranch: (botId: String) -> Unit
) {
    var renamingBot by remember { mutableStateOf<BotEntity?>(null) }
    var renameDraft by remember { mutableStateOf("") }
    var confirmingDeleteBot by remember { mutableStateOf<BotEntity?>(null) }

    val dateFormat = remember { SimpleDateFormat("dd MMM HH:mm", Locale.forLanguageTag("tr-TR")) }
    val rootId = remember(branchFamily, activeBotId) {
        branchFamily.firstOrNull { it.parentBotId.isBlank() }?.id
            ?: branchFamily.firstOrNull()?.rootBotId?.takeIf { it.isNotBlank() }
            ?: activeBotId
    }

    // Compute tree depth for visual indentation
    val depthById = remember(branchFamily, rootId) {
        val byId = branchFamily.associateBy { it.id }
        val depths = mutableMapOf<String, Int>()
        fun resolveDepth(bot: BotEntity, guard: Int = 0): Int {
            depths[bot.id]?.let { return it }
            if (bot.id == rootId || bot.parentBotId.isBlank() || guard > 6) return 0
            val parent = byId[bot.parentBotId] ?: return 1
            return (resolveDepth(parent, guard + 1) + 1).coerceAtMost(3)
        }
        branchFamily.forEach { depths[it.id] = resolveDepth(it) }
        depths
    }

    MorCamDialogShell(
        onDismissRequest = onDismiss,
        title = "Paralel Zaman Çizgileri",
        subtitle = "${branchFamily.size} dal bu hikayeye bağlı",
        icon = Icons.Default.AccountTree
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("chat_branch_tree_modal"),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (branchFamily.isEmpty()) {
                Text(
                    text = "Henüz bu sohbetten açılmış paralel bir dal yok. Herhangi bir mesajın menüsünden \"Buradan Dallan\" seçeneğiyle yeni bir zaman çizgisi oluşturabilirsin.",
                    fontFamily = LiterarySerifFontFamily,
                    color = MorCamTokens.LavenderLight,
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp)
                ) {
                    items(branchFamily, key = { it.id }) { branch ->
                        val isActive = branch.id == activeBotId
                        val isRoot = branch.id == rootId || branch.parentBotId.isBlank()
                        val depth = depthById[branch.id] ?: 0
                        val msgCount = messageCounts[branch.id] ?: 0
                        val title = when {
                            isRoot && branch.branchLabel.isBlank() -> "Ana Zaman Çizgisi"
                            branch.branchLabel.isNotBlank() -> branch.branchLabel
                            else -> "Paralel Dal"
                        }
                        val timeText = remember(branch.branchCreatedAt, branch.updatedAt) {
                            val ts = if (branch.branchCreatedAt > 0L) branch.branchCreatedAt else branch.updatedAt
                            if (ts > 0L) dateFormat.format(Date(ts)) else ""
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = (depth * 14).dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (depth > 0) {
                                Box(
                                    modifier = Modifier
                                        .width(12.dp)
                                        .height(2.dp)
                                        .background(Color(0x99C084FC))
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                            }

                            val cardShape = RoundedCornerShape(18.dp)
                            val cardBg = if (isActive) {
                                Brush.linearGradient(listOf(Color(0xB84C1D95), Color(0x9C2E1065)))
                            } else {
                                Brush.linearGradient(listOf(Color(0x7A1E0C3A), Color(0x66130626)))
                            }
                            val cardBorder = if (isActive) {
                                Brush.linearGradient(listOf(Color(0xFFE9D5FF), Color(0xFFC084FC)))
                            } else {
                                Brush.linearGradient(listOf(Color(0x66D8B4FE), Color(0x337C3AED)))
                            }

                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(cardShape)
                                    .background(cardBg)
                                    .border(BorderStroke(if (isActive) 1.3.dp else 0.9.dp, cardBorder), cardShape)
                                    .clickable {
                                        if (!isActive) {
                                            onSwitchBranch(branch.id)
                                        }
                                        onDismiss()
                                    }
                                    .padding(horizontal = 13.dp, vertical = 11.dp)
                                    .testTag("branch_tree_item_${branch.id}"),
                                verticalArrangement = Arrangement.spacedBy(5.dp)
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
                                            imageVector = if (isRoot) Icons.Default.AccountTree else Icons.AutoMirrored.Filled.CallSplit,
                                            contentDescription = null,
                                            tint = if (isActive) Color(0xFFF3E8FF) else Color(0xFFC084FC),
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Text(
                                            text = title,
                                            fontFamily = LiterarySerifFontFamily,
                                            color = Color.White,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        if (isActive) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(999.dp))
                                                    .background(Color(0x4034D399))
                                                    .border(BorderStroke(0.8.dp, Color(0xAA6EE7B7)), RoundedCornerShape(999.dp))
                                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                                            ) {
                                                Text(
                                                    text = "Aktif",
                                                    color = Color(0xFFD1FAE5),
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold
                                                )
                                            }
                                        }
                                    }

                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        IconButton(
                                            onClick = {
                                                renamingBot = branch
                                                renameDraft = branch.branchLabel.ifBlank { title }
                                            },
                                            modifier = Modifier
                                                .size(32.dp)
                                                .testTag("branch_rename_${branch.id}")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Edit,
                                                contentDescription = "Dalı yeniden adlandır",
                                                tint = Color(0xFFD8B4FE),
                                                modifier = Modifier.size(15.dp)
                                            )
                                        }
                                        if (branchFamily.size > 1) {
                                            IconButton(
                                                onClick = { confirmingDeleteBot = branch },
                                                modifier = Modifier
                                                    .size(32.dp)
                                                    .testTag("branch_delete_${branch.id}")
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.DeleteOutline,
                                                    contentDescription = "Dalı sil",
                                                    tint = Color(0xFFFCA5A5),
                                                    modifier = Modifier.size(15.dp)
                                                )
                                            }
                                        }
                                    }
                                }

                                if (branch.branchPointPreview.isNotBlank()) {
                                    Text(
                                        text = "\"${branch.branchPointPreview}\"",
                                        fontFamily = LiterarySerifFontFamily,
                                        color = Color(0xFFE9D5FF).copy(alpha = 0.85f),
                                        fontSize = 11.8.sp,
                                        lineHeight = 16.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Forum,
                                            contentDescription = null,
                                            tint = Color(0xFFBBA4E6),
                                            modifier = Modifier.size(12.dp)
                                        )
                                        Text(
                                            text = "$msgCount mesaj",
                                            color = Color(0xFFD8B4FE).copy(alpha = 0.86f),
                                            fontSize = 11.sp
                                        )
                                    }
                                    if (timeText.isNotBlank()) {
                                        Text(
                                            text = timeText,
                                            color = Color(0xFFBBA4E6).copy(alpha = 0.78f),
                                            fontSize = 10.8.sp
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

    renamingBot?.let { target ->
        MorCamDialogShell(
            onDismissRequest = { renamingBot = null },
            title = "Dalı Yeniden Adlandır",
            subtitle = "Paralel zaman çizgisi etiketi",
            icon = Icons.Default.Edit
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = renameDraft,
                    onValueChange = { renameDraft = it.take(60) },
                    singleLine = true,
                    label = { Text("Dal Adı") },
                    placeholder = { Text("Örn: İtiraf etseydim ne olurdu?") },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFFD8B4FE),
                        unfocusedBorderColor = Color(0x66D8B4FE),
                        focusedLabelColor = Color(0xFFE9D5FF),
                        unfocusedLabelColor = Color(0xFFBBA4E6)
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MorCamCapsuleButton(
                        text = "İptal",
                        onClick = { renamingBot = null },
                        variant = MorCamButtonVariant.Secondary,
                        modifier = Modifier.weight(1f)
                    )
                    MorCamCapsuleButton(
                        text = "Kaydet",
                        onClick = {
                            if (renameDraft.isNotBlank()) {
                                onRenameBranch(target.id, renameDraft.trim())
                            }
                            renamingBot = null
                        },
                        variant = MorCamButtonVariant.Primary,
                        icon = Icons.Default.Check,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }

    confirmingDeleteBot?.let { target ->
        MorCamDialogShell(
            onDismissRequest = { confirmingDeleteBot = null },
            title = "Dalı Sil",
            subtitle = "Diğer dallar etkilenmez",
            icon = Icons.Default.DeleteOutline
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(
                    text = "\"${target.branchLabel.ifBlank { target.aiName }}\" zaman çizgisini silmek istediğine emin misin? Diğer paralel dallar korunacaktır.",
                    fontFamily = LiterarySerifFontFamily,
                    color = MorCamTokens.LavenderLight,
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MorCamCapsuleButton(
                        text = "Vazgeç",
                        onClick = { confirmingDeleteBot = null },
                        variant = MorCamButtonVariant.Secondary,
                        modifier = Modifier.weight(1f)
                    )
                    MorCamCapsuleButton(
                        text = "Dalı Sil",
                        onClick = {
                            onDeleteBranch(target.id)
                            confirmingDeleteBot = null
                        },
                        variant = MorCamButtonVariant.Destructive,
                        icon = Icons.Default.DeleteOutline,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}
