package com.qingping.app.engine

import java.util.Locale

/**
 * Pure-JVM detector for photo/gallery/image-preview screens so QingPing never mistakes
 * a viewed screenshot or saved image of an ad for a live splash screen.
 */
object ImageViewerContextDetector {

    private val GALLERY_PACKAGES: Set<String> = setOf(
        "com.google.android.apps.photos",
        "com.miui.gallery",
        "com.coloros.gallery3d",
        "com.oneplus.gallery",
        "com.vivo.gallery",
        "com.huawei.photos",
        "com.hihonor.photos",
        "com.sec.android.gallery3d",
        "com.meizu.media.gallery",
        "com.android.gallery3d",
        "com.simplemobiletools.gallery",
        "com.fossify.gallery",
        "com.oppo.gallery3d"
    )

    private val SPLASH_OR_AD_ACTIVITY_MARKERS: List<String> = listOf(
        "splash",
        "adactivity",
        "interstitial",
        "openad"
    )

    private val IMAGE_VIEWER_ACTIVITY_TOKENS: List<String> = listOf(
        "imagegallery",
        "imagepreview",
        "photopreview",
        "photoviewer",
        "imageviewer",
        "picturepreview",
        "photobrowser",
        "imagebrowser",
        "mediapreview",
        "aiogallery",
        "galleryui",
        "galleryactivity",
        "albumpreview",
        "photogallery",
        "bigimage",
        "fullscreenimage",
        "imageshow",
        "viewphoto",
        "browseimage",
        "imagedetail",
        "singlephoto",
        "chatimage"
    )

    // Category A: unambiguous image-save actions (compact lowercase)
    private val CATEGORY_A_SAVE_ACTIONS: Set<String> = setOf(
        "保存图片",
        "保存到手机",
        "保存原图",
        "保存到相册",
        "下载图片",
        "下载原图",
        "saveimage",
        "savephoto"
    )

    // Category B: original-image / image-info / edit actions (compact lowercase)
    private val CATEGORY_B_EXACT_ACTIONS: Set<String> = setOf(
        "查看原图",
        "原图",
        "高清原图",
        "图片信息",
        "图片详情",
        "编辑图片"
    )

    // Category C: image viewer share / QR / OCR / wallpaper actions (compact lowercase)
    private val CATEGORY_C_VIEWER_ACTIONS: Set<String> = setOf(
        "发送给朋友",
        "识别图中二维码",
        "提取图中文字",
        "提取文字",
        "设为壁纸",
        "用其他应用打开",
        "在相册中打开",
        "分享图片"
    )

    // Category D: gallery index, image-viewer viewId hints, zoomable image view className hints
    private val GALLERY_INDEX_REGEX = Regex("""^(\d{1,3})\s*/\s*(\d{1,3})$""")

    private val CATEGORY_D_VIEW_ID_HINTS: List<String> = listOf(
        "image_gallery",
        "photo_view",
        "image_preview",
        "photo_preview",
        "gallery_pager",
        "media_viewer",
        "picture_viewer",
        "save_image",
        "original_image",
        "origin_image",
        "btn_save_pic",
        "iv_photo_view"
    )

    private val CATEGORY_D_CLASS_HINTS: List<String> = listOf(
        "photoview",
        "subsamplingscaleimageview",
        "zoomableimageview",
        "touchimageview",
        "pinchimageview",
        "gestureimageview",
        "bigimageview",
        "dragphotoview",
        "imagepreviewview"
    )

    private val UNAMBIGUOUS_VIEWER_ACTIONS: Set<String> = setOf(
        "保存图片",
        "保存到相册",
        "保存到手机",
        "保存原图",
        "查看原图",
        "识别图中二维码",
        "提取图中文字"
    )

    private val SUPPORTING_WIDGET_CLASS_HINTS: List<String> = listOf(
        "viewpager",
        "recyclerview",
        "photoview"
    )

    private val SUPPORTING_ACTION_LABELS: Set<String> = setOf(
        "分享",
        "转发",
        "收藏",
        "删除",
        "更多",
        "关闭",
        "返回"
    )

    private val WHITESPACE_REGEX = Regex("""\s+""")

    fun isImageViewerContext(
        packageName: String?,
        activityName: String?,
        nodes: List<UiNodeSnapshot>
    ): Boolean {
        val normalizedPkg = packageName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (normalizedPkg.isNotEmpty() && normalizedPkg in GALLERY_PACKAGES) {
            return true
        }

        val normalizedAct = activityName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (normalizedAct.isNotEmpty() &&
            SPLASH_OR_AD_ACTIVITY_MARKERS.none { normalizedAct.contains(it) } &&
            IMAGE_VIEWER_ACTIVITY_TOKENS.any { normalizedAct.contains(it) }
        ) {
            return true
        }

        if (nodes.isEmpty()) return false

        var hasCategoryA = false
        var hasCategoryB = false
        var hasCategoryC = false
        var hasCategoryD = false
        var hasUnambiguousAction = false
        var hasSupportingViewerWidget = false

        for (node in nodes) {
            if (!node.isVisibleToUser) continue

            val viewIdLower = node.viewId?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (viewIdLower.isNotEmpty() && CATEGORY_D_VIEW_ID_HINTS.any { viewIdLower.contains(it) }) {
                hasCategoryD = true
            }

            val classLower = node.className?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (classLower.isNotEmpty()) {
                if (CATEGORY_D_CLASS_HINTS.any { classLower.contains(it) }) {
                    hasCategoryD = true
                }
                if (SUPPORTING_WIDGET_CLASS_HINTS.any { classLower.contains(it) }) {
                    hasSupportingViewerWidget = true
                }
            }

            for (rawLabel in node.candidateLabels) {
                val trimmed = rawLabel.trim()
                if (trimmed.isEmpty()) continue
                val compact = normalizeCompactLower(trimmed)
                if (compact.isEmpty()) continue

                if (compact.length <= 24) {
                    if (compact in CATEGORY_A_SAVE_ACTIONS ||
                        CATEGORY_A_SAVE_ACTIONS.any { compact.contains(it) }
                    ) {
                        hasCategoryA = true
                    }

                    if (compact in CATEGORY_B_EXACT_ACTIONS ||
                        compact.startsWith("原图(") ||
                        compact.startsWith("查看原图(")
                    ) {
                        hasCategoryB = true
                    }

                    if (compact in CATEGORY_C_VIEWER_ACTIONS ||
                        CATEGORY_C_VIEWER_ACTIONS.any { compact.contains(it) }
                    ) {
                        hasCategoryC = true
                    }

                    if (compact in UNAMBIGUOUS_VIEWER_ACTIONS ||
                        UNAMBIGUOUS_VIEWER_ACTIONS.any { compact.contains(it) }
                    ) {
                        hasUnambiguousAction = true
                    }

                    if (compact in SUPPORTING_ACTION_LABELS) {
                        hasSupportingViewerWidget = true
                    }
                }

                if (!hasCategoryD && trimmed.length <= 12) {
                    val match = GALLERY_INDEX_REGEX.matchEntire(trimmed)
                    if (match != null) {
                        val first = match.groupValues[1].toIntOrNull()
                        val second = match.groupValues[2].toIntOrNull()
                        if (first != null && second != null && first >= 1 && first <= second) {
                            hasCategoryD = true
                        }
                    }
                }
            }

            val categoryCount = (if (hasCategoryA) 1 else 0) +
                (if (hasCategoryB) 1 else 0) +
                (if (hasCategoryC) 1 else 0) +
                (if (hasCategoryD) 1 else 0)
            if (categoryCount >= 2 || (hasUnambiguousAction && hasSupportingViewerWidget)) {
                return true
            }
        }

        return false
    }

    private fun normalizeCompactLower(raw: String): String {
        val noWs = WHITESPACE_REGEX.replace(raw, "")
        val sb = StringBuilder(noWs.length)
        for (ch in noWs) {
            val mapped = when (ch) {
                '（' -> '('
                '）' -> ')'
                else -> ch
            }
            sb.append(mapped)
        }
        return sb.toString().lowercase(Locale.ROOT)
    }
}
