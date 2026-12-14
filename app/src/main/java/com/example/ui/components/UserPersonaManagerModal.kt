package com.example.ui.components

import android.widget.Toast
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.InterFontFamily
import com.example.ui.theme.LiterarySerifFontFamily
import com.example.util.UserPersonaStore

/**
 * Centralized Mor Cam Persona Profile Manager modal.
 * Allows creating, editing, deleting, setting a default persona, and 1-tap applying
 * to a bot or wizard step when [onApplyPersona] is provided.
 */
@Composable
fun UserPersonaManagerModal(
    onDismiss: () -> Unit,
    onApplyPersona: ((UserPersonaStore.UserPersona) -> Unit)? = null
) {
    val context = LocalContext.current
    var personas by remember { mutableStateOf(UserPersonaStore.loadPersonas(context)) }
    var editingPersona by remember { mutableStateOf<UserPersonaStore.UserPersona?>(null) }
    var isCreatingNew by remember { mutableStateOf(false) }

    MorCamDialogShell(
        onDismissRequest = onDismiss,
        title = "Kullanıcı Personaları",
        subtitle = "Tüm karakter ve evrenlerde tek dokunuşla kullanabileceğin kimliklerin",
        icon = Icons.Default.Person,
        maxWidthFraction = 0.94f
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 540.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            MorCamCapsuleButton(
                text = "Yeni Persona Ekle",
                onClick = {
                    editingPersona = null
                    isCreatingNew = true
                },
                variant = MorCamButtonVariant.Primary,
                icon = Icons.Default.Add,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("add_user_persona_button")
            )

            if (personas.isEmpty()) {
                MorCamGlassCard(cornerRadius = 16.dp) {
                    Text(
                        text = "Henüz kayıtlı bir persona profilin yok. Yeni bir kimlik ekleyerek yeni karakter kurulumlarında adını ve rolünü tek dokunuşla doldurabilirsin.",
                        fontFamily = InterFontFamily,
                        color = MorCamTokens.LavenderMuted,
                        fontSize = 12.sp,
                        lineHeight = 17.5.sp
                    )
                }
            } else {
                personas.forEach { persona ->
                    MorCamGlassCard(
                        cornerRadius = 16.dp,
                        highlighted = persona.isDefault,
                        modifier = Modifier.testTag("persona_card_${persona.id}")
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = persona.name,
                                    fontFamily = LiterarySerifFontFamily,
                                    color = MorCamTokens.SilverLavenderBright,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (persona.ageOrRole.isNotBlank()) {
                                    Text(
                                        text = persona.ageOrRole,
                                        fontFamily = InterFontFamily,
                                        color = MorCamTokens.LavenderSoft,
                                        fontSize = 11.2.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (persona.isDefault) {
                                Spacer(modifier = Modifier.width(6.dp))
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(Color(0x55A855F7))
                                        .border(0.8.dp, MorCamTokens.RimGradient, RoundedCornerShape(50))
                                        .padding(horizontal = 8.dp, vertical = 2.5.dp)
                                ) {
                                    Text(
                                        text = "★ Varsayılan",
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

                        if (persona.description.isNotBlank()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = persona.description,
                                fontFamily = InterFontFamily,
                                color = MorCamTokens.LavenderLight,
                                fontSize = 12.sp,
                                lineHeight = 16.5.sp,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (onApplyPersona != null) {
                                MorCamCapsuleButton(
                                    text = "Uygula",
                                    onClick = {
                                        onApplyPersona(persona)
                                        onDismiss()
                                    },
                                    variant = MorCamButtonVariant.Primary,
                                    icon = Icons.Default.Check,
                                    modifier = Modifier.testTag("apply_persona_${persona.id}")
                                )
                            }
                            if (!persona.isDefault) {
                                MorCamCircleIconButton(
                                    icon = Icons.Outlined.StarBorder,
                                    contentDescription = "Varsayılan Yap",
                                    onClick = {
                                        personas = UserPersonaStore.setDefaultPersona(context, persona.id)
                                        Toast.makeText(context, "${persona.name} varsayılan persona yapıldı.", Toast.LENGTH_SHORT).show()
                                    },
                                    size = 36.dp
                                )
                            } else {
                                MorCamCircleIconButton(
                                    icon = Icons.Default.Star,
                                    contentDescription = "Varsayılan Persona",
                                    onClick = {},
                                    isActive = true,
                                    size = 36.dp
                                )
                            }
                            MorCamCircleIconButton(
                                icon = Icons.Default.Edit,
                                contentDescription = "Düzenle",
                                onClick = {
                                    editingPersona = persona
                                    isCreatingNew = false
                                },
                                size = 36.dp
                            )
                            MorCamCircleIconButton(
                                icon = Icons.Default.Delete,
                                contentDescription = "Sil",
                                onClick = {
                                    personas = UserPersonaStore.deletePersona(context, persona.id)
                                },
                                isDestructive = true,
                                size = 36.dp
                            )
                        }
                    }
                }
            }
        }
    }

    if (isCreatingNew || editingPersona != null) {
        val target = editingPersona
        var nameInput by remember(target, isCreatingNew) { mutableStateOf(target?.name ?: "") }
        var roleInput by remember(target, isCreatingNew) { mutableStateOf(target?.ageOrRole ?: "") }
        var descInput by remember(target, isCreatingNew) { mutableStateOf(target?.description ?: "") }
        var setAsDefault by remember(target, isCreatingNew) { mutableStateOf(target?.isDefault ?: personas.isEmpty()) }

        MorCamDialogShell(
            onDismissRequest = {
                isCreatingNew = false
                editingPersona = null
            },
            title = if (target == null) "Yeni Persona Oluştur" else "Personayı Düzenle",
            subtitle = "Karakterlerin sana nasıl hitap edeceğini ve seni nasıl tanıyacağını belirle",
            icon = Icons.Default.Person
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Adın / Takma Adın", fontFamily = LiterarySerifFontFamily, color = MorCamTokens.LavenderSoft, fontSize = 12.sp)
                MorCamGlassTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    placeholder = "Örn: Arda, Selin, Kael...",
                    modifier = Modifier.testTag("persona_name_input")
                )
                Text("Yaş / Kısa Unvan (Opsiyonel)", fontFamily = LiterarySerifFontFamily, color = MorCamTokens.LavenderSoft, fontSize = 12.sp)
                MorCamGlassTextField(
                    value = roleInput,
                    onValueChange = { roleInput = it },
                    placeholder = "Örn: 22 yaş · Gizemli Akademi Öğrencisi"
                )
                Text("Görünüm, Kişilik & Hikaye Rolün", fontFamily = LiterarySerifFontFamily, color = MorCamTokens.LavenderSoft, fontSize = 12.sp)
                MorCamGlassTextField(
                    value = descInput,
                    onValueChange = { descInput = it },
                    placeholder = "Karakterlerin senin hakkında bilmesi gereken özellikler...",
                    singleLine = false,
                    minHeight = 84.dp,
                    modifier = Modifier.testTag("persona_desc_input")
                )
                MorCamChipPill(
                    label = if (setAsDefault) "★ Varsayılan Persona Olarak Ayarla" else "Varsayılan Persona Olarak Ayarla",
                    selected = setAsDefault,
                    onClick = { setAsDefault = !setAsDefault }
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    MorCamCapsuleButton(
                        text = "İptal",
                        onClick = {
                            isCreatingNew = false
                            editingPersona = null
                        },
                        variant = MorCamButtonVariant.Secondary,
                        modifier = Modifier.weight(1f)
                    )
                    MorCamCapsuleButton(
                        text = "Kaydet",
                        onClick = {
                            if (nameInput.isNotBlank()) {
                                personas = UserPersonaStore.savePersona(
                                    context = context,
                                    name = nameInput,
                                    description = descInput,
                                    ageOrRole = roleInput,
                                    isDefault = setAsDefault,
                                    existingId = target?.id
                                )
                                isCreatingNew = false
                                editingPersona = null
                            }
                        },
                        enabled = nameInput.isNotBlank(),
                        variant = MorCamButtonVariant.Primary,
                        modifier = Modifier
                            .weight(1.1f)
                            .testTag("save_persona_button")
                    )
                }
            }
        }
    }
}
