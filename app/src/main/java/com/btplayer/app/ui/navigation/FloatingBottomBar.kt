package com.btplayer.app.ui.navigation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.PeopleOutline
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.btplayer.app.ui.theme.LocalBtPalette

enum class MainTab(
    val route: String,
    val label: String,
    val icon: ImageVector,
) {
    HOME("tab_home", "首页", Icons.Outlined.Download),
    SEARCH("tab_search", "搜索", Icons.Outlined.Search),
    FOLLOWING("tab_following", "关注", Icons.Outlined.PeopleOutline),
    HISTORY("tab_history", "历史", Icons.Outlined.History),
    SETTINGS("tab_settings", "设置", Icons.Outlined.Settings),
}

object SecondaryRoutes {
    const val PARSE = "parse"
    const val DETAIL = "detail/{torrentId}"
    const val IMAGE_VIEWER = "image_viewer/{torrentId}/{initialIndex}"
    const val PREVIEW = "preview/{torrentId}/{fileIndex}"
    const val STORAGE_CLEANUP = "storage_cleanup"
    const val SOURCE_MANAGEMENT = "source_management"
    const val SOURCE_LICENSES = "source_licenses"
    const val SOURCE_MEDIA = "source_media/{key}"
    const val ACTOR_WORKS = "actor_works/{key}"

    fun detail(torrentId: String): String = "detail/$torrentId"
    fun imageViewer(torrentId: String, initialIndex: Int): String = "image_viewer/$torrentId/$initialIndex"
    fun preview(torrentId: String, fileIndex: Int): String = "preview/$torrentId/$fileIndex"
    fun sourceMedia(key: String): String = "source_media/$key"
    fun actorWorks(key: String): String = "actor_works/$key"
}

/**
 * Floating frosted pill navigation bar mirroring jm-tauri-darkmode's MobileBottomNav.
 */
@Composable
fun FloatingBottomBar(
    currentTab: MainTab,
    onSelect: (MainTab) -> Unit,
    hasFollowingNews: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBtPalette.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = palette.glassBg,
            border = BorderStroke(1.dp, palette.glassBorder),
            shadowElevation = if (palette.isDark) 12.dp else 6.dp,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MainTab.entries.forEach { tab ->
                    val active = tab == currentTab
                    val interaction = remember { MutableInteractionSource() }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(20.dp))
                            .background(if (active) palette.accentTint else Color.Transparent)
                            .clickable(
                                interactionSource = interaction,
                                indication = null,
                                onClick = { onSelect(tab) },
                            )
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .width(16.dp)
                                .height(3.dp)
                                .clip(CircleShape)
                                .background(if (active) palette.accent else Color.Transparent),
                        )
                        Box {
                            Icon(
                                imageVector = tab.icon,
                                contentDescription = tab.label,
                                modifier = Modifier.size(20.dp),
                                tint = if (active) palette.accent else palette.inkMuted,
                            )
                            if (tab == MainTab.FOLLOWING && hasFollowingNews) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(palette.danger),
                                )
                            }
                        }
                        Text(
                            text = tab.label,
                            fontSize = 10.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) palette.accent else palette.inkMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
