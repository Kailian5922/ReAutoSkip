package top.xjunz.automator.util

import org.junit.Assert.*
import org.junit.Test
import top.xjunz.automator.model.Result
import top.xjunz.automator.util.SkipRuleEngine.Bounds
import top.xjunz.automator.util.SkipRuleEngine.CandidateInput
import top.xjunz.automator.util.SkipRuleEngine.ClickTracker
import top.xjunz.automator.util.SkipRuleEngine.SelectionResult

class SkipRuleEngineTest {

    private val portraitWindow = Bounds(0, 0, 1080, 2400)
    private val landscapeWindow = Bounds(0, 0, 2400, 1080)

    @Test
    fun checkText_acceptsCommonSkipAndCloseAdLabels() {
        val validLabels = listOf(
            "跳过",
            "跳過",
            "跳过 5",
            "跳过 5s",
            "跳过 5S",
            "跳过 5秒",
            "5秒后跳过",
            "跳过广告",
            "跳过广告 5s",
            "跳过广告 5秒",
            "跳过广告(5s)",
            "跳过广告（5秒）",
            "点击跳过广告",
            "5秒后跳过广告",
            "5秒后自动跳过",
            "跳过 | 5s",
            "跳过｜3秒",
            "跳过 · 5s",
            "跳过\n3s",
            "  跳过 3s  ",
            "跳过 Skip",
            "Skip",
            "SKIP",
            "Skip Ad",
            "Skip Ads",
            "Skip Ad (5s)",
            "Skip in 5s",
            "关闭广告",
            "關閉廣告",
            "关闭广告 3s",
            "× 关闭广告",
            "Close Ad",
            "Close Ads",
            "Close Ad 5s",
            "关闭 3",
            "关闭 3s",
            "关闭 3S",
            "关闭 3秒",
            "3s 关闭",
            "5秒后关闭",
            "3s后可关闭",
            "3秒可关闭",
            "关闭(5s)",
            "关闭 | 5s",
            "× 关闭 3s",
            "点击关闭 3s",
            "關閉 3秒",
            "3秒後關閉"
        )
        for (label in validLabels) {
            val outcome = SkipRuleEngine.checkText(label)
            assertTrue("Expected valid text to pass: '$label'", outcome.passed)
        }
    }

    @Test
    fun checkText_rejectsBareCloseFalsePositivesAndLongText() {
        val invalidLabels = listOf(
            "",
            "   ",
            "关闭",
            "關閉",
            "点击关闭",
            "× 关闭",
            "关闭 3 个窗口",
            "关闭5G",
            "关闭2024通知",
            "跳过此步",
            "跳过引导",
            "跳过登录",
            "跳过绑定",
            "跳过片头",
            "跳过片尾",
            "自动跳过",
            "自動跳過",
            "Skip Intro",
            "Skip Login",
            "Skip Next",
            "skipping",
            "skipped",
            "autoskip",
            "开通VIP会员即可免广告自动跳过",
            "拖动「跳过」按钮可移动其位置",
            "Click here to skip this tutorial"
        )
        for (label in invalidLabels) {
            val outcome = SkipRuleEngine.checkText(label)
            assertFalse("Expected invalid text to be rejected: '$label'", outcome.passed)
        }
    }

    @Test
    fun splitSiblingCountdownHelpers_workAccurately() {
        assertTrue(SkipRuleEngine.isBareCloseText("关闭"))
        assertTrue(SkipRuleEngine.isBareCloseText("關閉"))
        assertTrue(SkipRuleEngine.isBareCloseText("× 关闭"))
        assertTrue(SkipRuleEngine.isBareCloseText("点击关闭"))
        assertFalse(SkipRuleEngine.isBareCloseText("关闭 3s"))
        assertFalse(SkipRuleEngine.isBareCloseText("关闭广告"))
        assertFalse(SkipRuleEngine.isBareCloseText("跳过"))

        assertTrue(SkipRuleEngine.isPureCountdownText("5"))
        assertTrue(SkipRuleEngine.isPureCountdownText("5s"))
        assertTrue(SkipRuleEngine.isPureCountdownText("5S"))
        assertTrue(SkipRuleEngine.isPureCountdownText("5秒"))
        assertTrue(SkipRuleEngine.isPureCountdownText("| 5s"))
        assertTrue(SkipRuleEngine.isPureCountdownText("(3)"))
        assertFalse(SkipRuleEngine.isPureCountdownText("5G"))
        assertFalse(SkipRuleEngine.isPureCountdownText("2024"))
        assertFalse(SkipRuleEngine.isPureCountdownText("跳过"))
    }

    @Test
    fun checkRegion_allowsAllEdgesAndCorners_rejectsCenterAndOffscreen() {
        // Top-right, top-left, top-center
        assertTrue(SkipRuleEngine.checkRegion(Bounds(860, 80, 1040, 160), portraitWindow).passed)
        assertTrue(SkipRuleEngine.checkRegion(Bounds(40, 80, 220, 160), portraitWindow).passed)
        assertTrue(SkipRuleEngine.checkRegion(Bounds(450, 80, 630, 160), portraitWindow).passed)

        // Bottom-right, bottom-left, bottom-center
        assertTrue(SkipRuleEngine.checkRegion(Bounds(860, 2150, 1040, 2230), portraitWindow).passed)
        assertTrue(SkipRuleEngine.checkRegion(Bounds(40, 2150, 220, 2230), portraitWindow).passed)
        assertTrue(SkipRuleEngine.checkRegion(Bounds(450, 2150, 630, 2230), portraitWindow).passed)

        // Middle-right and middle-left edges
        assertTrue(SkipRuleEngine.checkRegion(Bounds(860, 1160, 1040, 1240), portraitWindow).passed)
        assertTrue(SkipRuleEngine.checkRegion(Bounds(40, 1160, 220, 1240), portraitWindow).passed)

        // Dead center rejected
        val centerOutcome = SkipRuleEngine.checkRegion(Bounds(450, 1160, 630, 1240), portraitWindow)
        assertFalse(centerOutcome.passed)
        assertEquals(Result.REASON_ILLEGAL_LOCATION, centerOutcome.failReason and Result.REASON_ILLEGAL_LOCATION)

        // Off-screen rejected
        assertFalse(SkipRuleEngine.checkRegion(Bounds(-200, 80, -20, 160), portraitWindow).passed)
        assertFalse(SkipRuleEngine.checkRegion(Bounds(1200, 80, 1380, 160), portraitWindow).passed)
    }

    @Test
    fun checkRegion_handlesDialogWindowWithNonZeroOffset() {
        val dialogWindow = Bounds(100, 300, 980, 1900) // 880 x 1600
        // Dialog top-left
        assertTrue(SkipRuleEngine.checkRegion(Bounds(120, 320, 260, 400), dialogWindow).passed)
        // Dialog top-right
        assertTrue(SkipRuleEngine.checkRegion(Bounds(820, 320, 960, 400), dialogWindow).passed)
        // Dialog bottom-center
        assertTrue(SkipRuleEngine.checkRegion(Bounds(440, 1780, 640, 1860), dialogWindow).passed)
        // Dialog dead center (center of dialog is x=540, y=1100)
        assertFalse(SkipRuleEngine.checkRegion(Bounds(450, 1060, 630, 1140), dialogWindow).passed)
    }

    @Test
    fun checkRegion_landscapeAllowsCornersAndRejectsCenter() {
        assertTrue(SkipRuleEngine.checkRegion(Bounds(40, 40, 220, 120), landscapeWindow).passed)
        assertTrue(SkipRuleEngine.checkRegion(Bounds(2180, 40, 2360, 120), landscapeWindow).passed)
        assertTrue(SkipRuleEngine.checkRegion(Bounds(40, 940, 220, 1020), landscapeWindow).passed)
        assertTrue(SkipRuleEngine.checkRegion(Bounds(2180, 940, 2360, 1020), landscapeWindow).passed)
        assertFalse(SkipRuleEngine.checkRegion(Bounds(1100, 500, 1300, 580), landscapeWindow).passed)
    }

    @Test
    fun checkSize_acceptsNormalAndLargeFontButtons_rejectsDecoysAndBanners() {
        // Normal pill & large-font pill
        assertTrue(SkipRuleEngine.checkSize(Bounds(860, 80, 1040, 170), portraitWindow).passed)
        assertTrue(SkipRuleEngine.checkSize(Bounds(640, 80, 1040, 200), portraitWindow).passed)

        // 1x1 decoy rejected
        assertFalse(SkipRuleEngine.checkSize(Bounds(900, 100, 901, 101), portraitWindow).passed)
        // Empty rect rejected
        assertFalse(SkipRuleEngine.checkSize(Bounds(100, 100, 100, 150), portraitWindow).passed)
        // Overly wide banner rejected (>= 45% width = 486px)
        assertFalse(SkipRuleEngine.checkSize(Bounds(400, 80, 1000, 180), portraitWindow).passed)
        // Overly tall view rejected (>= 14% height = 336px)
        assertFalse(SkipRuleEngine.checkSize(Bounds(860, 80, 1040, 480), portraitWindow).passed)
    }

    @Test
    fun selectTarget_mergesNestedContainerAndChildTextView() {
        val container = candidate(
            payload = "container",
            hash = 1,
            rawText = "跳过",
            fromText = false,
            clickable = true,
            bounds = Bounds(840, 70, 1050, 170)
        )
        val childText = candidate(
            payload = "child",
            hash = 2,
            rawText = "跳过 5s",
            fromText = true,
            clickable = false,
            bounds = Bounds(860, 85, 1030, 155)
        )
        val result = SkipRuleEngine.selectTarget(listOf(container, childText))
        assertTrue(result is SelectionResult.Selected)
        val selected = (result as SelectionResult.Selected).candidate
        assertEquals("child", selected.input.payload)
        assertEquals("跳过 5s", selected.displayText)
    }

    @Test
    fun selectTarget_filtersOutInvisibleEditableAndLongTextDecoys() {
        // Mirrors TestActivity layout: tv_hint + EditText + skip_target + an invisible decoy
        val hint = candidate(
            payload = "hint",
            hash = 1,
            rawText = "拖动「跳过」按钮可移动其位置",
            bounds = Bounds(100, 1100, 980, 1200)
        )
        val editText = candidate(
            payload = "edit",
            hash = 2,
            editable = true,
            rawText = "跳过",
            bounds = Bounds(40, 1900, 1040, 2020)
        )
        val invisibleDecoy = candidate(
            payload = "decoy",
            hash = 3,
            visible = false,
            rawText = "跳过",
            bounds = Bounds(40, 80, 220, 160)
        )
        val realButton = candidate(
            payload = "skip_target",
            hash = 4,
            rawText = "跳过",
            bounds = Bounds(40, 80, 220, 160) // top-left!
        )
        val result = SkipRuleEngine.selectTarget(listOf(hint, editText, invisibleDecoy, realButton))
        assertTrue(result is SelectionResult.Selected)
        assertEquals("skip_target", (result as SelectionResult.Selected).candidate.input.payload)
    }

    @Test
    fun selectTarget_prefersSingleHighConfidenceAdButtonOverPlainSkip() {
        val backgroundPlain = candidate(
            payload = "bg_plain",
            hash = 1,
            rawText = "跳过",
            bounds = Bounds(40, 2150, 220, 2230)
        )
        val adCountdown = candidate(
            payload = "ad_btn",
            hash = 2,
            rawText = "跳过 5s",
            bounds = Bounds(860, 80, 1040, 160)
        )
        val result = SkipRuleEngine.selectTarget(listOf(backgroundPlain, adCountdown))
        assertTrue(result is SelectionResult.Selected)
        assertEquals("ad_btn", (result as SelectionResult.Selected).candidate.input.payload)
    }

    @Test
    fun selectTarget_rejectsAmbiguousMultiplePlainTargets() {
        val btn1 = candidate(payload = "b1", hash = 1, rawText = "跳过", bounds = Bounds(40, 80, 220, 160))
        val btn2 = candidate(payload = "b2", hash = 2, rawText = "跳过", bounds = Bounds(860, 2150, 1040, 2230))
        val result = SkipRuleEngine.selectTarget(listOf(btn1, btn2))
        assertTrue(result is SelectionResult.Failed)
        val failed = result as SelectionResult.Failed
        assertEquals(
            Result.REASON_ILLEGAL_TARGET or Result.REASON_MASK_TRANSVERSE,
            failed.failReason
        )
    }

    @Test
    fun selectTarget_reportsLocationAndSizeFailuresAboveHintTextFailure() {
        val hint = candidate(
            payload = "hint",
            hash = 1,
            rawText = "拖动「跳过」按钮可移动其位置",
            bounds = Bounds(100, 1100, 980, 1200)
        )
        val centeredSkip = candidate(
            payload = "skip",
            hash = 2,
            rawText = "跳过",
            bounds = Bounds(450, 1160, 630, 1240)
        )
        val locResult = SkipRuleEngine.selectTarget(listOf(hint, centeredSkip))
        assertTrue(locResult is SelectionResult.Failed)
        assertEquals(
            Result.REASON_ILLEGAL_LOCATION,
            (locResult as SelectionResult.Failed).failReason and Result.REASON_ILLEGAL_LOCATION
        )

        val oversizedSkip = candidate(
            payload = "skip_big",
            hash = 3,
            rawText = "跳过",
            bounds = Bounds(400, 80, 1040, 180)
        )
        val sizeResult = SkipRuleEngine.selectTarget(listOf(hint, oversizedSkip))
        assertTrue(sizeResult is SelectionResult.Failed)
        assertEquals(
            Result.REASON_ILLEGAL_SIZE,
            (sizeResult as SelectionResult.Failed).failReason and Result.REASON_ILLEGAL_SIZE
        )
    }

    @Test
    fun selectTarget_supportsContentDescriptionIconAndFallbackViewId() {
        val iconButton = candidate(
            payload = "icon_close",
            hash = 1,
            rawText = "关闭广告",
            fromText = false,
            bounds = Bounds(40, 80, 140, 180)
        )
        assertTrue(SkipRuleEngine.selectTarget(listOf(iconButton)) is SelectionResult.Selected)

        val canvasViewIdButton = CandidateInput(
            payload = "pangle_canvas",
            nodeHash = 2,
            visibleToUser = true,
            editable = false,
            rawText = null,
            fromTextProperty = false,
            skipTextCheck = true,
            fallbackLabel = "[id:tt_splash_skip_btn]",
            clickable = true,
            bounds = Bounds(880, 80, 1030, 160),
            windowBounds = portraitWindow
        )
        val viewIdResult = SkipRuleEngine.selectTarget(listOf(canvasViewIdButton))
        assertTrue(viewIdResult is SelectionResult.Selected)
        assertEquals("[id:tt_splash_skip_btn]", (viewIdResult as SelectionResult.Selected).candidate.displayText)
    }

    @Test
    fun clickTracker_throttlesEscalatesToTouchAndResetsOnPackageSwitch() {
        val tracker = ClickTracker()
        val rect = Bounds(860, 80, 1040, 160)

        // 1st attempt: ACTION_CLICK, counted
        val d1 = tracker.evaluate("com.example.app", rect, 1000L)
        assertEquals(ClickTracker.Directive.Click(forceTouchInjection = false, isRetry = false), d1)
        assertTrue(tracker.recordAttempt("com.example.app", rect, 1000L, usedTouchInjection = false, isRetry = false))

        // 100ms later: throttled during dismiss animation
        assertEquals(ClickTracker.Directive.Throttle, tracker.evaluate("com.example.app", rect, 1100L))

        // 350ms later: still on screen -> escalate to touch injection, do NOT double-count
        val d2 = tracker.evaluate("com.example.app", rect, 1350L)
        assertEquals(ClickTracker.Directive.Click(forceTouchInjection = true, isRetry = true), d2)
        assertFalse(tracker.recordAttempt("com.example.app", rect, 1350L, usedTouchInjection = true, isRetry = true))

        // 700ms later: 3rd attempt allowed
        val d3 = tracker.evaluate("com.example.app", rect, 1700L)
        assertEquals(ClickTracker.Directive.Click(forceTouchInjection = true, isRetry = true), d3)
        assertFalse(tracker.recordAttempt("com.example.app", rect, 1700L, usedTouchInjection = true, isRetry = true))

        // 1100ms later: maxAttempts (3) reached -> throttled
        assertEquals(ClickTracker.Directive.Throttle, tracker.evaluate("com.example.app", rect, 2100L))

        // Switching to launcher and immediately reopening app resets throttle & allows fresh count
        tracker.onPackageChanged("com.android.launcher")
        val d4 = tracker.evaluate("com.example.app", rect, 2300L)
        assertEquals(ClickTracker.Directive.Click(forceTouchInjection = false, isRetry = false), d4)
        assertTrue(tracker.recordAttempt("com.example.app", rect, 2300L, usedTouchInjection = false, isRetry = false))

        // Later in-app popup ad (>5s later) in the same app is counted as a new skip
        val popupRect = Bounds(450, 2150, 630, 2230)
        val d5 = tracker.evaluate("com.example.app", popupRect, 8000L)
        assertEquals(ClickTracker.Directive.Click(forceTouchInjection = false, isRetry = false), d5)
        assertTrue(tracker.recordAttempt("com.example.app", popupRect, 8000L, usedTouchInjection = false, isRetry = false))
    }

    @Test
    fun checkText_supportsSpacedSkipVariantsAndRejectsSkipBlank() {
        assertTrue(SkipRuleEngine.checkText("跳 过").passed)
        assertTrue(SkipRuleEngine.checkText("跳 过 5s").passed)
        assertTrue(SkipRuleEngine.checkText("跳 過").passed)
        assertFalse(SkipRuleEngine.checkText("跳过空白").passed)
    }

    @Test
    fun structuralSplash_detectsPangleCanvasCircularSkipViewAndIgnoresCtaPill() {
        // Mirrors Coolapk + ByteDance/Pangle splash ad screenshot:
        // - Top-right CTA pill "[小红书] 立即前往 >>" with a small logo ImageView inside
        // - Below it: Canvas-drawn circular android.view.View ("跳过" drawn on Canvas, text=null, desc=null)
        // - Center-bottom: "向上滑动" + "跳转至详情页或第三方应用"
        // - Bottom-left: leaf TextView "广告"
        val ctaIcon = snap(
            payload = "cta_logo",
            cls = "android.widget.ImageView",
            clickable = false,
            bounds = Bounds(790, 120, 860, 190)
        )
        val ctaText = snap(
            payload = "cta_text",
            cls = "android.widget.TextView",
            text = "立即前往",
            bounds = Bounds(870, 125, 1020, 185)
        )
        val ctaPill = snap(
            payload = "cta_pill",
            cls = "android.widget.LinearLayout",
            clickable = true,
            bounds = Bounds(770, 110, 1060, 200),
            children = listOf(ctaIcon, ctaText)
        )
        val disclaimer = snap(
            payload = "disclaimer",
            cls = "android.widget.TextView",
            text = "跳转至详情页或第三方应用",
            bounds = Bounds(260, 1560, 820, 1620)
        )
        val adContentFrame = snap(
            payload = "ad_content",
            cls = "android.widget.FrameLayout",
            bounds = Bounds(0, 0, 1080, 1960),
            children = listOf(ctaPill, disclaimer)
        )
        val canvasSkipCircle = snap(
            payload = "csj_skip_circle",
            cls = "android.view.View",
            clickable = true,
            bounds = Bounds(920, 290, 1035, 405)
        )
        val adBadge = snap(
            payload = "ad_badge",
            cls = "android.widget.TextView",
            text = "广告",
            bounds = Bounds(40, 1780, 160, 1830)
        )
        val splashRoot = snap(
            payload = "splash_frame",
            cls = "android.widget.FrameLayout",
            bounds = Bounds(0, 0, 1080, 1960),
            children = listOf(adContentFrame, canvasSkipCircle, adBadge)
        )

        val match = SkipRuleEngine.findStructuralSplashSkipTarget(
            root = splashRoot,
            windowBounds = portraitWindow,
            hasSplashAdMarker = true,
            allowGenericSkipId = true
        )
        assertNotNull(match)
        assertEquals("csj_skip_circle", match!!.node.payload)
        assertTrue(match.preferTouchInjection)
    }

    @Test
    fun structuralSplash_detectsPangleUgenVirtualNodeImageSkipAndIgnoresCtaIcon() {
        val window2k = Bounds(0, 0, 1440, 3200)
        val ctaIcon = snap(
            payload = "cta_logo",
            cls = "android.widget.ImageView",
            bounds = Bounds(1050, 160, 1130, 240)
        )
        val ctaText = snap(
            payload = "cta_text",
            cls = "android.widget.TextView",
            text = "立即前往",
            bounds = Bounds(1140, 165, 1380, 235)
        )
        val ctaPill = snap(
            payload = "cta_pill",
            cls = "android.view.ViewGroup",
            bounds = Bounds(1030, 150, 1400, 250),
            children = listOf(ctaIcon, ctaText)
        )
        val ugenSkipImage = snap(
            payload = "ugen_skip_img",
            cls = "android.widget.ImageView",
            clickable = false,
            bounds = Bounds(1220, 360, 1380, 520) // 160x160 on 2K screen
        )
        val skipWrapper = snap(
            payload = "ugen_skip_wrapper",
            cls = "android.view.ViewGroup",
            clickable = false,
            bounds = Bounds(1210, 350, 1390, 530),
            children = listOf(ugenSkipImage)
        )
        val headerBar = snap(
            payload = "ugen_header",
            cls = "android.view.ViewGroup",
            bounds = Bounds(0, 120, 1440, 560),
            children = listOf(ctaPill, skipWrapper)
        )
        val swipeHint = snap(
            payload = "swipe_hint",
            cls = "android.widget.TextView",
            text = "向上滑动",
            bounds = Bounds(560, 2000, 880, 2080)
        )
        val virtualNode = snap(
            payload = "virtual_node",
            cls = "android.view.ViewGroup",
            desc = "virtualNode",
            bounds = Bounds(0, 0, 1440, 2600),
            children = listOf(headerBar, swipeHint)
        )

        val match = SkipRuleEngine.findStructuralSplashSkipTarget(
            root = virtualNode,
            windowBounds = window2k,
            hasSplashAdMarker = true,
            allowGenericSkipId = true
        )
        assertNotNull(match)
        assertEquals("ugen_skip_img", match!!.node.payload)
        assertEquals("[sdk:csj_ugen]", match.displayText)
        assertTrue(match.preferTouchInjection)
    }

    @Test
    fun structuralSplash_detectsInteractiveAdSiblingAndSafeGenericSkipId() {
        val badge = snap(
            payload = "interactive_badge",
            cls = "android.widget.TextView",
            text = "互动广告 | 已Wi-Fi预加载",
            bounds = Bounds(540, 90, 860, 150)
        )
        val skipBtn = snap(
            payload = "interactive_skip",
            cls = "android.widget.LinearLayout",
            clickable = true,
            bounds = Bounds(880, 80, 1040, 160)
        )
        val header = snap(
            payload = "header",
            cls = "android.widget.FrameLayout",
            bounds = Bounds(0, 0, 1080, 2400),
            children = listOf(badge, skipBtn)
        )
        val interactiveMatch = SkipRuleEngine.findStructuralSplashSkipTarget(
            root = header,
            windowBounds = portraitWindow,
            hasSplashAdMarker = true,
            allowGenericSkipId = true
        )
        assertNotNull(interactiveMatch)
        assertEquals("interactive_skip", interactiveMatch!!.node.payload)

        // Safe vs unsafe generic skip view IDs
        assertTrue(SkipRuleEngine.isSafeSkipViewId("btn_splash_skip", allowGeneric = true))
        assertTrue(SkipRuleEngine.isSafeSkipViewId("iv_skip", allowGeneric = true))
        assertFalse(SkipRuleEngine.isSafeSkipViewId("iv_skip", allowGeneric = false))
        assertTrue(SkipRuleEngine.isSafeSkipViewId("tt_splash_skip_btn", allowGeneric = false))
        assertFalse(SkipRuleEngine.isSafeSkipViewId("video_skip_next", allowGeneric = true))
        assertFalse(SkipRuleEngine.isSafeSkipViewId("btn_skip_intro", allowGeneric = true))
        assertFalse(SkipRuleEngine.isSafeSkipViewId("skip_head_switch", allowGeneric = true))
    }

    @Test
    fun structuralSplash_doesNotTriggerWithoutSplashMarkerOnNormalPages() {
        val emptyCornerView = snap(
            payload = "normal_corner_view",
            cls = "android.view.View",
            clickable = true,
            bounds = Bounds(920, 100, 1030, 210)
        )
        val normalLabel = snap(
            payload = "normal_label",
            cls = "android.widget.TextView",
            text = "首页推荐",
            bounds = Bounds(40, 100, 300, 180)
        )
        val normalPage = snap(
            payload = "normal_frame",
            cls = "android.widget.FrameLayout",
            bounds = Bounds(0, 0, 1080, 2400),
            children = listOf(emptyCornerView, normalLabel)
        )
        val match = SkipRuleEngine.findStructuralSplashSkipTarget(
            root = normalPage,
            windowBounds = portraitWindow,
            hasSplashAdMarker = false,
            allowGenericSkipId = true
        )
        assertNull(match)
    }

    private fun snap(
        payload: String,
        cls: String,
        viewId: String? = null,
        text: String? = null,
        desc: String? = null,
        visible: Boolean = true,
        editable: Boolean = false,
        clickable: Boolean = false,
        bounds: Bounds,
        children: List<SkipRuleEngine.UiNodeSnapshot<String>> = emptyList()
    ): SkipRuleEngine.UiNodeSnapshot<String> = SkipRuleEngine.UiNodeSnapshot(
        payload = payload,
        nodeHash = payload.hashCode(),
        className = cls,
        viewIdEntry = viewId,
        text = text,
        contentDescription = desc,
        visibleToUser = visible,
        editable = editable,
        clickable = clickable,
        bounds = bounds,
        childCount = children.size,
        children = children
    )

    private fun candidate(
        payload: String,
        hash: Int,
        visible: Boolean = true,
        editable: Boolean = false,
        rawText: CharSequence? = "跳过",
        fromText: Boolean = true,
        skipTextCheck: Boolean = false,
        clickable: Boolean = true,
        bounds: Bounds,
        windowBounds: Bounds? = portraitWindow
    ): CandidateInput<String> = CandidateInput(
        payload = payload,
        nodeHash = hash,
        visibleToUser = visible,
        editable = editable,
        rawText = rawText,
        fromTextProperty = fromText,
        skipTextCheck = skipTextCheck,
        clickable = clickable,
        bounds = bounds,
        windowBounds = windowBounds
    )
}
