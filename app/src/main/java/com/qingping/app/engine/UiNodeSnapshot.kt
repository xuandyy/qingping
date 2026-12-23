package com.qingping.app.engine

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

data class UiRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2
    val isNonEmpty: Boolean get() = width > 0 && height > 0
}

data class UiNodeSnapshot(
    val index: Int,
    val viewId: String?,
    val text: String?,
    val contentDescription: String?,
    val className: String?,
    val bounds: UiRect,
    val isClickable: Boolean,
    val isVisibleToUser: Boolean,
    val isEnabled: Boolean,
    val parentIndex: Int
) {
    val labelText: String
        get() = (text?.takeIf { it.isNotBlank() } ?: contentDescription.orEmpty()).trim()
}

data class SnapshotResult(
    val nodes: List<UiNodeSnapshot>,
    val rawNodes: List<AccessibilityNodeInfo>
)

object AccessibilityNodeMapper {
    private const val MAX_DEPTH = 22
    private const val MAX_NODES = 320

    fun capture(root: AccessibilityNodeInfo): SnapshotResult {
        val snapshots = ArrayList<UiNodeSnapshot>(64)
        val rawNodes = ArrayList<AccessibilityNodeInfo>(64)
        val rect = Rect()

        fun traverse(node: AccessibilityNodeInfo, parentIndex: Int, depth: Int) {
            if (depth > MAX_DEPTH || snapshots.size >= MAX_NODES) return
            val currentIndex = snapshots.size
            node.getBoundsInScreen(rect)
            snapshots.add(
                UiNodeSnapshot(
                    index = currentIndex,
                    viewId = node.viewIdResourceName,
                    text = node.text?.toString(),
                    contentDescription = node.contentDescription?.toString(),
                    className = node.className?.toString(),
                    bounds = UiRect(rect.left, rect.top, rect.right, rect.bottom),
                    isClickable = node.isClickable,
                    isVisibleToUser = node.isVisibleToUser,
                    isEnabled = node.isEnabled,
                    parentIndex = parentIndex
                )
            )
            rawNodes.add(node)

            val childCount = node.childCount
            for (i in 0 until childCount) {
                if (snapshots.size >= MAX_NODES) break
                val child = node.getChild(i) ?: continue
                traverse(child, currentIndex, depth + 1)
            }
        }

        traverse(root, parentIndex = -1, depth = 0)
        return SnapshotResult(snapshots, rawNodes)
    }
}
