package com.qingping.app.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageViewerContextDetectorTest {

    private fun node(
        index: Int,
        text: String? = null,
        desc: String? = null,
        viewId: String? = null,
        className: String? = "android.widget.TextView",
        visible: Boolean = true
    ): UiNodeSnapshot = UiNodeSnapshot(
        index = index,
        viewId = viewId,
        text = text,
        contentDescription = desc,
        className = className,
        bounds = UiRect(0, 0, 200, 100),
        isClickable = true,
        isVisibleToUser = visible,
        isEnabled = true,
        parentIndex = -1
    )

    @Test
    fun detectsKnownGalleryPackages() {
        assertTrue(ImageViewerContextDetector.isImageViewerContext("com.google.android.apps.photos", null, emptyList()))
        assertTrue(ImageViewerContextDetector.isImageViewerContext("com.miui.gallery", null, emptyList()))
        assertTrue(ImageViewerContextDetector.isImageViewerContext("com.coloros.gallery3d", null, emptyList()))
        assertTrue(ImageViewerContextDetector.isImageViewerContext("com.huawei.photos", null, emptyList()))
        assertTrue(ImageViewerContextDetector.isImageViewerContext("com.oppo.gallery3d", null, emptyList()))
    }

    @Test
    fun detectsImageViewerActivityNamesUnlessDedicatedSplashOrAd() {
        assertTrue(
            ImageViewerContextDetector.isImageViewerContext(
                "com.example.chat",
                "com.example.chat.ui.ImageGalleryUI",
                emptyList()
            )
        )
        assertTrue(
            ImageViewerContextDetector.isImageViewerContext(
                "com.example.social",
                "com.example.social.PhotoPreviewActivity",
                emptyList()
            )
        )
        assertFalse(
            ImageViewerContextDetector.isImageViewerContext(
                "com.example.news",
                "com.example.news.SplashImageShowActivity",
                emptyList()
            )
        )
        assertFalse(
            ImageViewerContextDetector.isImageViewerContext(
                "com.example.news",
                "com.example.news.OpenAdPhotoPreviewActivity",
                emptyList()
            )
        )
    }

    @Test
    fun detectsTrustworthyNodeCombinationsAndIgnoresRealSplashAds() {
        // Two distinct categories: Category A (保存图片) + Category D (gallery index 1/5)
        assertTrue(
            ImageViewerContextDetector.isImageViewerContext(
                "com.example.social",
                "com.example.social.MainActivity",
                listOf(
                    node(0, text = "1 / 5"),
                    node(1, text = "保存图片")
                )
            )
        )

        // Category B (原图(2.4M)) + Category C (识别图中二维码)
        assertTrue(
            ImageViewerContextDetector.isImageViewerContext(
                "com.example.social",
                "com.example.social.MainActivity",
                listOf(
                    node(0, text = "原图（2.4M）"),
                    node(1, text = "识别图中二维码")
                )
            )
        )

        // Unambiguous image viewer action + supporting viewer widget (ViewPager / 更多)
        assertTrue(
            ImageViewerContextDetector.isImageViewerContext(
                "com.example.social",
                "com.example.social.DetailActivity",
                listOf(
                    node(0, className = "androidx.viewpager2.widget.ViewPager2"),
                    node(1, desc = "保存到相册")
                )
            )
        )

        // Invisible image-viewer nodes must not trigger
        assertFalse(
            ImageViewerContextDetector.isImageViewerContext(
                "com.example.social",
                "com.example.social.MainActivity",
                listOf(
                    node(0, text = "保存图片", visible = false),
                    node(1, text = "查看原图", visible = false)
                )
            )
        )

        // Real splash ad must NOT trigger false positive
        assertFalse(
            ImageViewerContextDetector.isImageViewerContext(
                "com.example.news",
                "com.example.news.SplashActivity",
                listOf(
                    node(0, text = "跳过 3s", viewId = "com.example.news:id/tv_skip"),
                    node(1, text = "广告", viewId = "com.example.news:id/tv_ad_badge"),
                    node(2, text = "点击跳转详情", className = "android.widget.TextView"),
                    node(3, className = "androidx.viewpager.widget.ViewPager"),
                    node(4, text = "关闭")
                )
            )
        )
    }
}
