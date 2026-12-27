package dev.bicycle.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.bicycle.app.R
import dev.bicycle.app.core.AppLanguage
import dev.bicycle.app.ui.components.LeadingIcon
import dev.bicycle.app.ui.components.SectionCard
import dev.bicycle.app.ui.components.Tone
import dev.bicycle.app.ui.theme.BicycleThemeTokens

/** Language picker: System / Simplified Chinese / English, applied immediately. */
@Composable
fun LanguageScreen(modifier: Modifier = Modifier) {
    var selected by remember { mutableStateOf(AppLanguage.current()) }
    // Pick up changes made from Android 13+ system per-app language settings.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        selected = AppLanguage.current()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        SectionCard(
            title = stringResource(R.string.language_section),
            subtitle = stringResource(R.string.language_section_subtitle),
            icon = Icons.Filled.Translate,
        ) {
            LanguageOptionCard(
                icon = Icons.Filled.BrightnessAuto,
                title = stringResource(R.string.language_system),
                detail = stringResource(R.string.language_system_detail),
                selected = selected == AppLanguage.System,
                onClick = {
                    if (selected != AppLanguage.System) {
                        AppLanguage.apply(AppLanguage.System)
                        selected = AppLanguage.System
                    }
                },
            )
            LanguageOptionCard(
                icon = Icons.Filled.Language,
                title = stringResource(R.string.language_chinese),
                detail = stringResource(R.string.language_chinese_detail),
                selected = selected == AppLanguage.Chinese,
                onClick = {
                    if (selected != AppLanguage.Chinese) {
                        AppLanguage.apply(AppLanguage.Chinese)
                        selected = AppLanguage.Chinese
                    }
                },
            )
            LanguageOptionCard(
                icon = Icons.Filled.Language,
                title = stringResource(R.string.language_english),
                detail = stringResource(R.string.language_english_detail),
                selected = selected == AppLanguage.English,
                onClick = {
                    if (selected != AppLanguage.English) {
                        AppLanguage.apply(AppLanguage.English)
                        selected = AppLanguage.English
                    }
                },
            )
        }
        Text(
            text = stringResource(R.string.language_note),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}

@Composable
private fun LanguageOptionCard(
    icon: ImageVector,
    title: String,
    detail: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val tokens = BicycleThemeTokens.colors
    val shape = RoundedCornerShape(14.dp)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = shape,
        color = if (selected) tokens.brandContainer.copy(alpha = 0.5f) else tokens.cardSurfaceSubtle,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else tokens.cardBorder,
        ),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LeadingIcon(
                icon = icon,
                boxSize = 38.dp,
                tone = if (selected) Tone.Brand else Tone.Neutral,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                )
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (selected) {
                Icon(
                    Icons.Filled.CheckCircle,
                    contentDescription = stringResource(R.string.language_selected),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}
