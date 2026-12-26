package com.qingping.app.engine

import android.graphics.Rect
import android.os.Build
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
    val parentIndex: Int,
    val childCount: Int? = null
) {
    /** 同时返回 text 与 contentDescription，避免 text="3" 时漏掉 contentDescription="跳过广告" */
    val candidateLabels: List<String>
        get() {
            val t = text?.trim().orEmpty()
            val d = contentDescription?.trim().orEmpty()
            return when {
                t.isNotEmpty() && d.isNotEmpty() && !t.equals(d, ignoreCase = true) -> listOf(t, d)
                t.isNotEmpty() -> listOf(t)
                d.isNotEmpty() -> listOf(d)
                else -> emptyList()
            }
        }

    val labelText: String
        get() = candidateLabels.firstOrNull().orEmpty()
}

data class SnapshotResult(
    val nodes: List<UiNodeSnapshot>,
    val rawNodes: List<AccessibilityNodeInfo>,
    val hasPasswordOrEditable: Boolean = false,
    val hasPasswordOrFocusedInput: Boolean = false,
    val isComplete: Boolean = true
) {
    fun recycleLegacyNodes() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            for (node in rawNodes) {
                try {
                    @Suppress("DEPRECATION")
                    node.recycle()
                } catch (_: Exception) {
                }
            }
        }
    }
}

object AccessibilityNodeMapper {
    private const val MAX_DEPTH = 22
    private const val MAX_NODES = 320

    fun capture(root: AccessibilityNodeInfo): SnapshotResult {
        val snapshots = ArrayList<UiNodeSnapshot>(64)
        val rawNodes = ArrayList<AccessibilityNodeInfo>(64)
        val rect = Rect()
        var hasPasswordOrEditable = false
        var hasPasswordOrFocusedInput = false
        var isComplete = true

        fun traverse(node: AccessibilityNodeInfo, parentIndex: Int, depth: Int) {
            if (depth > MAX_DEPTH || snapshots.size >= MAX_NODES) {
                isComplete = false
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    @Suppress("DEPRECATION") node.recycle()
                }
                return
            }
            val currentIndex = snapshots.size
            if (node.isPassword || node.isEditable) {
                hasPasswordOrEditable = true
                if (node.isPassword || node.isFocused) hasPasswordOrFocusedInput = true
                // Never inspect typed text, passwords or their descendants.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    @Suppress("DEPRECATION") node.recycle()
                }
                return
            }
            node.getBoundsInScreen(rect)
            snapshots.add(
                UiNodeSnapshot(
                    index = currentIndex,
                    viewId = node.viewIdResourceName,
                    text = node.text?.takeIf { it.length <= 90 }?.toString(),
                    contentDescription = node.contentDescription?.takeIf { it.length <= 90 }?.toString(),
                    className = node.className?.toString(),
                    bounds = UiRect(rect.left, rect.top, rect.right, rect.bottom),
                    isClickable = node.isClickable,
                    isVisibleToUser = node.isVisibleToUser,
                    isEnabled = node.isEnabled,
                    parentIndex = parentIndex,
                    childCount = node.childCount
                )
            )
            rawNodes.add(node)

            val childCount = node.childCount
            for (i in 0 until childCount) {
                if (snapshots.size >= MAX_NODES) {
                    isComplete = false
                    break
                }
                val child = node.getChild(i)
                if (child == null) {
                    isComplete = false
                    continue
                }
                traverse(child, currentIndex, depth + 1)
            }
        }

        traverse(root, parentIndex = -1, depth = 0)
        return SnapshotResult(
            snapshots, rawNodes, hasPasswordOrEditable = hasPasswordOrEditable,
            hasPasswordOrFocusedInput = hasPasswordOrFocusedInput, isComplete = isComplete
        )
    }
}
