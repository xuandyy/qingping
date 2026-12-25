package com.qingping.app.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.qingping.app.data.InstalledAppResolver
import com.qingping.app.ui.theme.LocalQingPingColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun SectionLabel(
    text: String,
    modifier: Modifier = Modifier
) {
    val colors = LocalQingPingColors.current
    Text(
        text = text,
        color = colors.inkSecondary,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.4.sp,
        modifier = modifier.padding(start = 4.dp, bottom = 8.dp)
    )
}

@Composable
fun UtilitySurfaceCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = LocalQingPingColors.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, colors.hairline),
        shadowElevation = 0.dp
    ) {
        Column(content = content)
    }
}

@Composable
fun HairlineDivider(
    modifier: Modifier = Modifier,
    startIndent: Dp = 16.dp
) {
    val colors = LocalQingPingColors.current
    HorizontalDivider(
        modifier = modifier.padding(start = startIndent),
        thickness = 1.dp,
        color = colors.hairline
    )
}

@Composable
fun CobaltSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    Switch(
        checked = checked,
        enabled = enabled,
        onCheckedChange = { next ->
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onCheckedChange(next)
        },
        colors = SwitchDefaults.colors(
            checkedThumbColor = colors.cobaltOnAccent,
            checkedTrackColor = colors.cobalt,
            checkedBorderColor = colors.cobalt,
            uncheckedThumbColor = colors.switchOffThumb,
            uncheckedTrackColor = colors.switchOffTrack,
            uncheckedBorderColor = colors.switchOffTrack,
            disabledCheckedThumbColor = colors.cobaltOnAccent.copy(alpha = 0.7f),
            disabledCheckedTrackColor = colors.cobalt.copy(alpha = 0.35f),
            disabledCheckedBorderColor = colors.cobalt.copy(alpha = 0.35f),
            disabledUncheckedThumbColor = colors.switchOffThumb.copy(alpha = 0.6f),
            disabledUncheckedTrackColor = colors.switchOffTrack.copy(alpha = 0.45f),
            disabledUncheckedBorderColor = colors.switchOffTrack.copy(alpha = 0.45f)
        )
    )
}

@Composable
fun <T> SegmentedSelector(
    items: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalQingPingColors.current
    val haptic = LocalHapticFeedback.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(colors.subtleBlock)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        items.forEach { item ->
            val isSelected = item == selected
            val bg by animateColorAsState(
                targetValue = if (isSelected) colors.segmentSelected else colors.subtleBlock,
                label = "seg_bg"
            )
            val fg by animateColorAsState(
                targetValue = if (isSelected) colors.cobalt else colors.inkSecondary,
                label = "seg_fg"
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(bg)
                    .then(
                        if (isSelected) {
                            Modifier.border(1.dp, colors.hairline, RoundedCornerShape(8.dp))
                        } else {
                            Modifier
                        }
                    )
                    .clickable {
                        if (!isSelected) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSelect(item)
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = labelOf(item),
                    color = fg,
                    fontSize = 13.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium
                )
            }
        }
    }
}

/**
 * 真实已安装应用图标展示组件：优先同步命中内存缓存避免闪烁，按原比例渲染不拉伸，卸载后退回首字母块。
 */
@Composable
fun AppIconBox(
    packageName: String,
    appName: String,
    appResolver: InstalledAppResolver,
    size: Dp = 38.dp,
    modifier: Modifier = Modifier
) {
    val colors = LocalQingPingColors.current
    var bitmap by remember(packageName) {
        mutableStateOf(appResolver.getCachedIcon(packageName))
    }

    LaunchedEffect(packageName) {
        if (bitmap == null) {
            bitmap = withContext(Dispatchers.IO) {
                appResolver.resolveAppIcon(packageName)
            }
        }
    }

    val loaded = bitmap
    if (loaded != null) {
        Image(
            bitmap = loaded,
            contentDescription = appName,
            contentScale = ContentScale.Fit,
            modifier = modifier
                .size(size)
                .clip(RoundedCornerShape(9.dp))
        )
    } else {
        val shape = RoundedCornerShape(9.dp)
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(colors.subtleBlock)
                .border(0.5.dp, colors.hairline, shape),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = appName.firstOrNull()?.uppercaseChar()?.toString() ?: "?",
                color = colors.inkSecondary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

/**
 * 底部弹窗内列表的嵌套滑动保护：
 * - 吸收列表滑到底部后的多余位移与甩动速度（available.y < 0），防止透传给外层 ModalBottomSheet 触发弹簧反复颤动；
 * - 吸收列表惯性回顶阶段的剩余速度，避免甩动回顶时误触弹窗回弹或关闭；
 * - 保留“列表已停在最顶部且用户手指主动下拉”时把下拉动作交给外层弹窗关闭的自然手感。
 */
@Composable
fun rememberBottomSheetListNestedScrollConnection(
    listState: LazyListState
): NestedScrollConnection = remember(listState) {
    object : NestedScrollConnection {
        override fun onPostScroll(
            consumed: Offset,
            available: Offset,
            source: NestedScrollSource
        ): Offset {
            if (available.y < 0f) {
                return Offset(0f, available.y)
            }
            if (available.y > 0f && (source != NestedScrollSource.UserInput || listState.canScrollBackward)) {
                return Offset(0f, available.y)
            }
            return Offset.Zero
        }

        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
            if (available.y < 0f) {
                return Velocity(0f, available.y)
            }
            if (available.y > 0f && (listState.canScrollBackward || consumed.y != 0f)) {
                return Velocity(0f, available.y)
            }
            return Velocity.Zero
        }
    }
}
