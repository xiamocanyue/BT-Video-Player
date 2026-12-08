package com.btplayer.app.ui.following

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material.icons.outlined.PersonRemove
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.btplayer.app.core.model.FollowedActorItem
import com.btplayer.app.ui.components.BtSectionCard
import com.btplayer.app.ui.components.CompactPillButton
import com.btplayer.app.ui.components.EmptyStatePanel
import com.btplayer.app.ui.components.formatRelativeTime
import com.btplayer.app.ui.theme.LocalBtPalette

@Composable
fun FollowingScreen(
    actors: List<FollowedActorItem>,
    onRefreshAll: () -> Unit,
    onOpenActor: (FollowedActorItem) -> Unit,
    onUnfollowActor: (FollowedActorItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = LocalBtPalette.current
    val newCount = actors.count { it.hasNewRelease }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(palette.windowBg)
            .statusBarsPadding()
            .padding(horizontal = 16.dp),
    ) {
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(text = "关注演员", style = MaterialTheme.typography.titleLarge, color = palette.inkPrimary)
                Text(
                    text = if (newCount > 0) "共 ${actors.size} 位 · $newCount 位有新作品" else "共 ${actors.size} 位 · 低并发限流追更",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.inkMuted,
                )
            }
            CompactPillButton(
                label = "检查更新",
                icon = Icons.Outlined.Refresh,
                onClick = onRefreshAll,
            )
        }

        Spacer(Modifier.height(14.dp))

        if (actors.isEmpty()) {
            EmptyStatePanel(
                icon = Icons.Outlined.PersonOutline,
                title = "还没有关注的演员",
                subtitle = "在搜索页或作品详情页关注演员后，这里会定期检查并标注 NEW 新片提醒",
            )
        } else {
            val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            LazyColumn(
                contentPadding = PaddingValues(bottom = navBottom + 124.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(actors, key = { "${it.sourceId}:${it.actorKey}" }) { actor ->
                    BtSectionCard(
                        modifier = Modifier.clickable { onOpenActor(actor) },
                        padding = PaddingValues(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(46.dp)
                                    .clip(CircleShape)
                                    .background(palette.insetSurface)
                                    .border(1.dp, palette.hairline, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (!actor.avatarRef.isNullOrBlank()) {
                                    AsyncImage(
                                        model = actor.avatarRef,
                                        contentDescription = actor.displayName,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Outlined.PersonOutline,
                                        contentDescription = null,
                                        tint = palette.inkMuted,
                                    )
                                }
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = actor.displayName,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = palette.inkPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (actor.hasNewRelease) {
                                        Box(
                                            modifier = Modifier
                                                .clip(CircleShape)
                                                .background(palette.danger)
                                                .padding(horizontal = 6.dp, vertical = 1.dp),
                                        ) {
                                            Text(
                                                text = "NEW",
                                                fontSize = 9.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = Color.White,
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = buildString {
                                        append("最新：")
                                        append(actor.latestObservedReleaseId ?: "暂无记录")
                                        append(" · 检查于 ")
                                        append(formatRelativeTime(actor.lastCheckedAt))
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.inkMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(onClick = { onUnfollowActor(actor) }) {
                                Icon(
                                    imageVector = Icons.Outlined.PersonRemove,
                                    contentDescription = "取消关注",
                                    tint = palette.inkMuted,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
