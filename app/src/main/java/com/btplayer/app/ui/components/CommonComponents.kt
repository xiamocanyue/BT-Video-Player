package com.btplayer.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.ViewAgenda
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.btplayer.app.ui.theme.LocalBtPalette
import java.io.File

@Composable
fun BtSectionCard(
    modifier: Modifier = Modifier,
    padding: PaddingValues = PaddingValues(14.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val palette = LocalBtPalette.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = palette.cardSurface,
        border = BorderStroke(1.dp, palette.hairline),
    ) {
        Column(modifier = Modifier.padding(padding), content = content)
    }
}

@Composable
fun FilterChipPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    badgeCount: Int? = null,
    maxLines: Int = 1,
) {
    val palette = LocalBtPalette.current
    val bg = if (selected) palette.inkPrimary else palette.cardSurface
    val fg = if (selected) palette.windowBg else palette.inkSecondary
    val border = if (selected) palette.inkPrimary else palette.hairline
    val shape = RoundedCornerShape(16.dp)

    Row(
        modifier = modifier
            .heightIn(min = 32.dp)
            .clip(shape)
            .background(bg)
            .border(1.dp, border, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = fg,
            maxLines = maxLines,
            overflow = if (maxLines > 1) TextOverflow.Ellipsis else TextOverflow.Clip,
        )
        if (badgeCount != null && badgeCount > 0) {
            Text(
                text = badgeCount.toString(),
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                color = if (selected) palette.windowBg.copy(alpha = 0.85f) else palette.accent,
            )
        }
    }
}

@Composable
fun ListGridViewToggle(
    isGrid: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBtPalette.current
    Row(
        modifier = modifier
            .height(34.dp)
            .clip(CircleShape)
            .background(palette.insetSurface)
            .border(1.dp, palette.hairline, CircleShape)
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ToggleIconSegment(
            icon = Icons.Outlined.GridView,
            contentDescription = "网格视图",
            selected = isGrid,
            onClick = { onToggle(true) },
        )
        ToggleIconSegment(
            icon = Icons.Outlined.ViewAgenda,
            contentDescription = "列表视图",
            selected = !isGrid,
            onClick = { onToggle(false) },
        )
    }
}

@Composable
private fun ToggleIconSegment(
    icon: ImageVector,
    contentDescription: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalBtPalette.current
    Box(
        modifier = Modifier
            .size(width = 32.dp, height = 28.dp)
            .clip(CircleShape)
            .background(if (selected) palette.cardSurface else Color.Transparent)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(16.dp),
            tint = if (selected) palette.inkPrimary else palette.inkMuted,
        )
    }
}

@Composable
fun EmptyStatePanel(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    val palette = LocalBtPalette.current
    BtSectionCard(
        modifier = modifier,
        padding = PaddingValues(horizontal = 24.dp, vertical = 32.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(palette.insetSurface),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = palette.inkSecondary,
                    modifier = Modifier.size(22.dp),
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = palette.inkPrimary,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(text = subtitle, style = MaterialTheme.typography.bodySmall, color = palette.inkMuted)
            }
            if (action != null) {
                Spacer(Modifier.height(6.dp))
                action()
            }
        }
    }
}

private data class CoverPlaceholderPalette(
    val lightStart: Color,
    val lightEnd: Color,
    val lightInk: Color,
    val darkStart: Color,
    val darkEnd: Color,
    val darkInk: Color,
)

private val CoverPlaceholderPalettes = listOf(
    CoverPlaceholderPalette(Color(0xFFDCE8FA), Color(0xFFC5D8F5), Color(0xFF163664), Color(0xFF1E304B), Color(0xFF152236), Color(0xFFDCEBFF)),
    CoverPlaceholderPalette(Color(0xFFE7DDF8), Color(0xFFD4C4F0), Color(0xFF392066), Color(0xFF2D2148), Color(0xFF1F1634), Color(0xFFEDE4FF)),
    CoverPlaceholderPalette(Color(0xFFD5EFEF), Color(0xFFBCE1E3), Color(0xFF104248), Color(0xFF16363C), Color(0xFF0F262B), Color(0xFFD7F7FA)),
    CoverPlaceholderPalette(Color(0xFFD8EEDF), Color(0xFFC0E0CB), Color(0xFF174528), Color(0xFF193524), Color(0xFF112519), Color(0xFFD9F7E4)),
    CoverPlaceholderPalette(Color(0xFFF6E4CE), Color(0xFFECD0B0), Color(0xFF5A330F), Color(0xFF3E2B18), Color(0xFF2B1D10), Color(0xFFFFEBD2)),
    CoverPlaceholderPalette(Color(0xFFF6DBE4), Color(0xFFEAC2D0), Color(0xFF631C37), Color(0xFF431E2E), Color(0xFF2E1420), Color(0xFFFFE2EC)),
    CoverPlaceholderPalette(Color(0xFFE0E5EC), Color(0xFFCDD5E0), Color(0xFF233042), Color(0xFF252D38), Color(0xFF1A2029), Color(0xFFE3EAF4)),
    CoverPlaceholderPalette(Color(0xFFECE6D4), Color(0xFFDDD4BA), Color(0xFF453B19), Color(0xFF342E1D), Color(0xFF242014), Color(0xFFF5EED6)),
)

private fun pickCoverPlaceholderPalette(seed: String): CoverPlaceholderPalette {
    var hash = 0
    for (ch in seed) {
        hash = 31 * hash + ch.code
    }
    val idx = (hash and 0x7FFFFFFF) % CoverPlaceholderPalettes.size
    return CoverPlaceholderPalettes[idx]
}

@Composable
fun PosterCoverBox(
    coverPathOrUrl: String?,
    codeBadge: String?,
    topLeftBadge: String? = null,
    topLeftBadgeColor: Color = Color(0xB8000000),
    progress: Float? = null,
    modifier: Modifier = Modifier,
    aspectRatio: Float = 3f / 4f,
    placeholderTitle: String? = null,
    colorSeed: String? = null,
    sourceCover: com.btplayer.app.core.model.CoverRef? = null,
) {
    val palette = LocalBtPalette.current
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(aspectRatio)
            .clip(RoundedCornerShape(12.dp))
            .background(palette.insetSurface)
            .border(1.dp, palette.hairline, RoundedCornerShape(12.dp)),
    ) {
        val compact = maxWidth < 84.dp
        // V7-34 A11: a cover file that no longer exists shows the text placeholder instead of an empty box.
        var failed by remember(coverPathOrUrl, sourceCover) { mutableStateOf(false) }
        val model = sourceCover ?: coverPathOrUrl?.takeIf { it.isNotBlank() }?.let { locator ->
            if (locator.startsWith("http://") || locator.startsWith("https://") || locator.startsWith("content://")) locator
            else File(locator)
        }
        if (model != null && !failed) {
            AsyncImage(
                model = model,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                onError = { failed = true },
            )
        } else {
            val label = placeholderTitle?.trim()?.takeIf { it.isNotEmpty() }
                ?: codeBadge?.trim()?.takeIf { it.isNotEmpty() }
            val seed = colorSeed?.takeIf { it.isNotBlank() } ?: label ?: ""
            val colors = pickCoverPlaceholderPalette(seed)
            val startColor = if (palette.isDark) colors.darkStart else colors.lightStart
            val endColor = if (palette.isDark) colors.darkEnd else colors.lightEnd
            val inkColor = if (palette.isDark) colors.darkInk else colors.lightInk
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Brush.verticalGradient(colors = listOf(startColor, endColor)))
                    .padding(horizontal = if (compact) 6.dp else 10.dp, vertical = if (compact) 6.dp else 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (label != null) {
                    Text(
                        text = label,
                        color = inkColor,
                        fontSize = if (compact) 10.sp else 13.sp,
                        lineHeight = if (compact) 13.sp else 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        maxLines = if (compact) 3 else 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Outlined.Movie,
                        contentDescription = null,
                        tint = inkColor.copy(alpha = 0.65f),
                        modifier = Modifier.size(if (compact) 24.dp else 34.dp),
                    )
                }
            }
        }

        if (!topLeftBadge.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(CircleShape)
                    .background(topLeftBadgeColor)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    text = topLeftBadge,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White,
                    maxLines = 1,
                )
            }
        }

        if (!codeBadge.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(start = 8.dp, end = 8.dp, bottom = if (progress != null) 12.dp else 8.dp)
                    .clip(CircleShape)
                    .background(Color(0x99000000))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    text = codeBadge,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 0.4.sp,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (progress != null) {
            LinearProgressIndicator(
                progress = { progress.coerceIn(0f, 1f) },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(4.dp),
                color = palette.accent,
                trackColor = Color(0x66000000),
            )
        }
    }
}

@Composable
fun CompactPillButton(
    label: String,
    icon: ImageVector? = null,
    primary: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBtPalette.current
    val bg = if (primary) palette.accent else palette.insetSurface
    val fg = if (primary) palette.onAccent else palette.inkPrimary
    Row(
        modifier = modifier
            .heightIn(min = 34.dp)
            .clip(CircleShape)
            .background(bg)
            .border(1.dp, if (primary) palette.accent else palette.hairline, CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            Icon(imageVector = icon, contentDescription = null, tint = fg, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(5.dp))
        }
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = fg,
            maxLines = 1,
        )
    }
}
