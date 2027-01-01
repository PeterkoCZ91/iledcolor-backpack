package com.batoh.feature.backpack

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.batoh.core.conversion.EffectCategory
import com.batoh.core.conversion.PanelEffect
import java.nio.ByteBuffer

internal val PanelEffect.titleRes: Int
    get() = when (this) {
        PanelEffect.PLASMA -> R.string.effect_plasma
        PanelEffect.STARS -> R.string.effect_stars
        PanelEffect.TUNNEL -> R.string.effect_tunnel
        PanelEffect.FIREWORKS -> R.string.effect_fireworks
        PanelEffect.MATRIX -> R.string.effect_matrix
        PanelEffect.FIRE -> R.string.effect_fire
        PanelEffect.EQUALIZER -> R.string.effect_equalizer
        PanelEffect.RAINBOW -> R.string.effect_rainbow
        PanelEffect.EYES -> R.string.effect_eyes
        PanelEffect.COOL -> R.string.effect_cool
        PanelEffect.HEART -> R.string.effect_heart
        PanelEffect.GHOST -> R.string.effect_ghost
    }

/** Button that opens the gallery of built-in effects; a tap on one sends it through the normal upload path. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EffectsButton(enabled: Boolean, viewModel: BackpackViewModel) {
    var open by rememberSaveable { mutableStateOf(false) }
    var category by rememberSaveable { mutableStateOf(EffectCategory.ANIMATIONS) }
    OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.effects_open))
    }
    if (!open) return
    ModalBottomSheet(onDismissRequest = { open = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.navigationBarsPadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(stringResource(R.string.effects_title), style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.semantics { heading() })
            Text(stringResource(R.string.effects_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = category == EffectCategory.ANIMATIONS,
                    onClick = { category = EffectCategory.ANIMATIONS },
                    label = { Text(stringResource(R.string.effects_category_animations)) }
                )
                FilterChip(
                    selected = category == EffectCategory.FUN,
                    onClick = { category = EffectCategory.FUN },
                    label = { Text(stringResource(R.string.effects_category_fun)) }
                )
            }
            PanelEffect.entries.filter { it.category == category }.chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { effect ->
                        EffectTile(effect, viewModel, Modifier.weight(1f)) {
                            open = false
                            viewModel.sendEffect(effect)
                        }
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun EffectTile(effect: PanelEffect, viewModel: BackpackViewModel, modifier: Modifier, onClick: () -> Unit) {
    val preview by produceState<ByteArray?>(null, effect) { value = viewModel.effectGif(effect) }
    val title = stringResource(effect.titleRes)
    Column(
        modifier.clickable(onClickLabel = stringResource(R.string.effects_send_a11y), role = Role.Button, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f), contentAlignment = Alignment.Center) {
            val gif = preview
            if (gif == null) CircularProgressIndicator()
            else AsyncImage(
                model = remember(gif) { ByteBuffer.wrap(gif) },
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.None
            )
        }
        Text(title, style = MaterialTheme.typography.titleSmall)
    }
}
