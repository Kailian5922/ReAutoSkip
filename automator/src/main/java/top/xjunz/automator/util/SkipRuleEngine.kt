package top.xjunz.automator.util

import top.xjunz.automator.model.Result
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure matching, geometry, deduplication, and click-throttling rules for ad-skip detection.
 *
 * Kept free of Android framework classes so every heuristic and edge case can be verified
 * directly by JVM unit tests.
 */
object SkipRuleEngine {

    /**
     * Keywords queried via `findAccessibilityNodeInfosByText`.
     * Note that "关闭"/"關閉" are strictly gated in [checkText] so bare close buttons are ignored
     * unless paired with "广告"/"廣告" or a countdown timer.
     */
    val SEARCH_KEYWORDS: Array<String> = arrayOf(
        "跳过",
        "跳 过",
        "跳過",
        "跳 過",
        "skip",
        "关闭",
        "關閉",
        "close ad"
    )

    /**
     * Unambiguous ad-SDK skip button view IDs (resource entry names) used as fallback
     * when text/contentDescription search yields no valid candidate.
     */
    val FALLBACK_AD_SKIP_VIEW_IDS: Array<String> = arrayOf(
        "tt_splash_skip_btn",
        "tt_splash_skip_tv",
        "ksad_splash_skip_view",
        "ksad_skip_view_area",
        "ksad_skip_view_skip",
        "splash_skip_btn",
        "ad_skip_btn",
        "btn_skip_ad"
    )

    /**
     * Compliance / interactive splash-ad disclaimer markers used to confirm that the current
     * screen is an active ad before running structural (no-text Canvas/UGen) skip matching.
     */
    val SPLASH_AD_MARKER_KEYWORDS: Array<String> = arrayOf(
        "第三方应用",
        "第三方app",
        "跳转至详情页",
        "落地页",
        "扭动手机",
        "扭一扭",
        "摇动手机",
        "点击或上滑",
        "向上滑动",
        "互动广告",
        "省钱好物"
    )

    private const val MAX_TEXT_LENGTH = 14
    private const val MAX_NON_ASCII_LETTER_COUNT = 7
    private const val MIN_TARGET_SIDE_PX = 8
    private const val MIN_STRUCTURAL_SIDE_PX = 24

    // Central exclusion box: buttons strictly inside [30%, 70%] X and [25%, 75%] Y are rejected;
    // all four corners and top/bottom/left/right edge bands are allowed.
    private const val CENTER_EXCLUDE_LEFT_RATIO = 0.30f
    private const val CENTER_EXCLUDE_RIGHT_RATIO = 0.70f
    private const val CENTER_EXCLUDE_TOP_RATIO = 0.25f
    private const val CENTER_EXCLUDE_BOTTOM_RATIO = 0.75f

    private const val PORTRAIT_MAX_WIDTH_RATIO = 0.45f
    private const val PORTRAIT_MAX_HEIGHT_RATIO = 0.14f
    private const val LANDSCAPE_MAX_WIDTH_RATIO = 0.28f
    private const val LANDSCAPE_MAX_HEIGHT_RATIO = 0.25f
    private const val MAX_AREA_RATIO = 0.08f

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val SKIP_WORD_EN_REGEX = Regex("(?<![a-z])skip(?![a-z])")
    private val SKIP_AD_EN_REGEX = Regex("(?<![a-z])skip\\s+ads?(?![a-z])")
    private val CLOSE_AD_EN_REGEX = Regex("(?<![a-z])close\\s+ads?(?![a-z])")
    private val SEPARATOR_REGEX = Regex("[\\s|｜·•()（）\\[\\]:：\\-/×✕]+")
    private val COUNTDOWN_CLOSE_REGEX =
        Regex("^(?:\\d{1,2}(?:s|秒)?(?:后|後)?可?)?(?:点击|點擊)?(?:关闭|關閉)(?:\\d{1,2}(?:s|秒)?)?$")
    private val BARE_CLOSE_REGEX =
        Regex("^[\\s|｜·•()（）\\[\\]:：\\-/×✕]*(?:点击|點擊)?(?:关闭|關閉)[\\s|｜·•()（）\\[\\]:：\\-/×✕]*$")
    private val PURE_COUNTDOWN_REGEX =
        Regex("^\\s*[|｜·•(\\[（]?\\s*\\d{1,2}\\s*(?:s|S|秒)?\\s*[)\\]）]?\\s*$")

    private val NEGATIVE_PHRASES: Array<String> = arrayOf(
        "跳过此步", "跳过步骤", "跳过引导", "跳过新手", "跳过登录", "跳过登陆", "跳过注册",
        "跳过绑定", "跳过验证", "跳过更新", "跳过片头", "跳过片尾", "跳过剧情", "跳过动画",
        "跳过开头", "跳过介绍", "跳过设置", "跳过全部", "跳过当前", "跳过本", "跳过该",
        "不再跳过", "暂不跳过", "跳过次数", "跳过记录", "跳过提示", "跳过检测", "跳过授权",
        "跳过空白",
        "跳過此步", "跳過步驟", "跳過引導", "跳過新手", "跳過登入", "跳過註冊", "跳過綁定",
        "跳過驗證", "跳過更新", "跳過片頭", "跳過片尾", "跳過劇情", "跳過動畫", "跳過設定",
        "不再跳過", "暫不跳過",
        "skip step", "skip intro", "skip login", "skip sign", "skip setup", "skip update",
        "skip tutorial", "skip all", "skip track", "skip next", "skip prev", "skip forward",
        "skip back", "auto skip", "autoskip"
    )

    private val UNSAFE_SKIP_ID_TOKENS: Array<String> = arrayOf(
        "video", "head", "tail", "next", "prev", "track", "intro", "login",
        "guide", "step", "update", "setting", "switch", "check", "toggle",
        "play", "music", "song", "chapter", "forward", "back", "rewind"
    )

    private val NON_SKIP_ACTION_TEXTS: Array<String> = arrayOf(
        "帮助", "取消", "退出", "设置", "确定", "立即前往", "立即下载",
        "查看详情", "去看看", "点击下载", "立即打开", "免费下载", "领券", "了解详情"
    )

    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        val isEmpty: Boolean get() = width <= 0 || height <= 0
        val exactCenterX: Float get() = (left + right) * 0.5f
        val exactCenterY: Float get() = (top + bottom) * 0.5f
        val area: Long get() = if (isEmpty) 0L else width.toLong() * height.toLong()

        fun containsPoint(x: Float, y: Float): Boolean =
            !isEmpty && x >= left && x <= right && y >= top && y <= bottom
    }

    data class CheckOutcome(
        val passed: Boolean,
        val failReason: Int = Result.REASON_NONE
    )

    data class TextCheckOutcome(
        val passed: Boolean,
        val normalizedText: String,
        val failReason: Int = Result.REASON_NONE,
        val highConfidence: Boolean = false
    )

    data class SizeCheckOutcome(
        val passed: Boolean,
        val portrait: Boolean,
        val failReason: Int = Result.REASON_NONE
    )

    data class CandidateInput<T>(
        val payload: T,
        val nodeHash: Int,
        val visibleToUser: Boolean,
        val editable: Boolean,
        val rawText: CharSequence?,
        val fromTextProperty: Boolean,
        val skipTextCheck: Boolean = false,
        val fallbackLabel: String? = null,
        val clickable: Boolean,
        val bounds: Bounds,
        val windowBounds: Bounds?
    )

    data class ValidatedCandidate<T>(
        val input: CandidateInput<T>,
        val displayText: String,
        val portrait: Boolean,
        val windowBounds: Bounds,
        val highConfidence: Boolean
    )

    data class FailedEvaluation<T>(
        val input: CandidateInput<T>,
        val displayText: String?,
        val portrait: Boolean?,
        val failReason: Int,
        val priority: Int
    )

    sealed class SelectionResult<out T> {
        data class Selected<T>(val candidate: ValidatedCandidate<T>) : SelectionResult<T>()
        data class Failed<T>(
            val failReason: Int,
            val representative: FailedEvaluation<T>? = null
        ) : SelectionResult<T>()
    }

    fun normalizeText(raw: CharSequence?): String {
        if (raw == null) return ""
        return raw.toString().trim().replace(WHITESPACE_REGEX, " ")
    }

    /**
     * Returns true if [raw] is a bare "关闭"/"關閉" label without digits or "广告",
     * which can be paired with an adjacent sibling countdown label inside a small button container.
     */
    fun isBareCloseText(raw: CharSequence?): Boolean {
        val normalized = normalizeText(raw)
        return normalized.isNotEmpty() && BARE_CLOSE_REGEX.matches(normalized)
    }

    /**
     * Returns true if [raw] is a short pure-countdown text such as "3", "3s", "5秒", "| 5s".
     */
    fun isPureCountdownText(raw: CharSequence?): Boolean {
        val normalized = normalizeText(raw)
        return normalized.isNotEmpty() && PURE_COUNTDOWN_REGEX.matches(normalized)
    }

    fun checkText(rawText: CharSequence?): TextCheckOutcome {
        val normalized = normalizeText(rawText)
        if (normalized.isEmpty()) {
            return TextCheckOutcome(
                passed = false,
                normalizedText = normalized,
                failReason = Result.REASON_ILLEGAL_TEXT or Result.REASON_MASK_TRANSVERSE
            )
        }
        if (normalized.length > MAX_TEXT_LENGTH) {
            return TextCheckOutcome(
                passed = false,
                normalizedText = normalized,
                failReason = Result.REASON_ILLEGAL_TEXT or Result.REASON_MASK_TRANSVERSE
            )
        }
        val nonAsciiLetterCount = normalized.count { it > '~' && Character.isLetter(it) }
        if (nonAsciiLetterCount > MAX_NON_ASCII_LETTER_COUNT) {
            return TextCheckOutcome(
                passed = false,
                normalizedText = normalized,
                failReason = Result.REASON_ILLEGAL_TEXT or Result.REASON_MASK_PORTRAIT
            )
        }

        val lower = normalized.lowercase(Locale.ROOT)
        val compactLower = lower.replace(" ", "")
        val hasDigit = normalized.any { it.isDigit() }

        // Reject known non-ad skip phrases (onboarding, login, media player controls, etc.).
        if (NEGATIVE_PHRASES.any { lower.contains(it) || compactLower.contains(it) }) {
            return TextCheckOutcome(
                passed = false,
                normalizedText = normalized,
                failReason = Result.REASON_ILLEGAL_TEXT
            )
        }
        // Reject app/setting labels like "自动跳过" when there is no countdown digit (e.g. in Shizuku list),
        // while still allowing countdown ad labels such as "5秒后自动跳过".
        if (!hasDigit && (compactLower.contains("自动跳过") || compactLower.contains("自動跳過"))) {
            return TextCheckOutcome(
                passed = false,
                normalizedText = normalized,
                failReason = Result.REASON_ILLEGAL_TEXT
            )
        }

        // 1. Explicit close-ad phrases: "关闭广告", "關閉廣告", "Close Ad(s)".
        if (compactLower.contains("关闭广告") || compactLower.contains("關閉廣告") || CLOSE_AD_EN_REGEX.containsMatchIn(lower)) {
            return TextCheckOutcome(passed = true, normalizedText = normalized, highConfidence = true)
        }

        // 2. Skip phrases: "跳过", "跳 过", "跳過", "跳 過", whole-word "skip".
        if (compactLower.contains("跳过") || compactLower.contains("跳過") || SKIP_WORD_EN_REGEX.containsMatchIn(lower)) {
            val highConfidence = hasDigit ||
                    compactLower.contains("广告") ||
                    compactLower.contains("廣告") ||
                    SKIP_AD_EN_REGEX.containsMatchIn(lower)
            return TextCheckOutcome(passed = true, normalizedText = normalized, highConfidence = highConfidence)
        }

        // 3. Countdown + "关闭"/"關閉" (e.g. "关闭 3s", "5秒后关闭", "3 | 关闭").
        if (compactLower.contains("关闭") || compactLower.contains("關閉")) {
            val stripped = lower.replace(SEPARATOR_REGEX, "")
            if (hasDigit && COUNTDOWN_CLOSE_REGEX.matches(stripped)) {
                return TextCheckOutcome(passed = true, normalizedText = normalized, highConfidence = true)
            }
        }

        return TextCheckOutcome(
            passed = false,
            normalizedText = normalized,
            failReason = Result.REASON_ILLEGAL_TEXT
        )
    }

    fun checkRegion(nodeBounds: Bounds, windowBounds: Bounds): CheckOutcome {
        if (nodeBounds.isEmpty || windowBounds.isEmpty) {
            return CheckOutcome(false, Result.REASON_ILLEGAL_LOCATION)
        }
        val relCenterX = nodeBounds.exactCenterX - windowBounds.left
        val relCenterY = nodeBounds.exactCenterY - windowBounds.top
        val winW = windowBounds.width.toFloat()
        val winH = windowBounds.height.toFloat()

        // Ensure the button center actually lies inside the window bounds.
        if (relCenterX < 0f || relCenterX > winW || relCenterY < 0f || relCenterY > winH) {
            val mask = (if (relCenterX < 0f || relCenterX > winW) Result.REASON_MASK_TRANSVERSE else 0) or
                    (if (relCenterY < 0f || relCenterY > winH) Result.REASON_MASK_PORTRAIT else 0)
            return CheckOutcome(false, Result.REASON_ILLEGAL_LOCATION or mask)
        }

        val inCenterX = relCenterX > winW * CENTER_EXCLUDE_LEFT_RATIO &&
                relCenterX < winW * CENTER_EXCLUDE_RIGHT_RATIO
        val inCenterY = relCenterY > winH * CENTER_EXCLUDE_TOP_RATIO &&
                relCenterY < winH * CENTER_EXCLUDE_BOTTOM_RATIO
        if (inCenterX && inCenterY) {
            return CheckOutcome(
                false,
                Result.REASON_ILLEGAL_LOCATION or Result.REASON_MASK_TRANSVERSE or Result.REASON_MASK_PORTRAIT
            )
        }
        return CheckOutcome(true)
    }

    fun checkSize(nodeBounds: Bounds, windowBounds: Bounds): SizeCheckOutcome {
        val isPortrait = windowBounds.width < windowBounds.height
        if (nodeBounds.isEmpty || windowBounds.isEmpty) {
            return SizeCheckOutcome(false, isPortrait, Result.REASON_ILLEGAL_SIZE)
        }
        val w = nodeBounds.width
        val h = nodeBounds.height
        if (w < MIN_TARGET_SIDE_PX) {
            return SizeCheckOutcome(false, isPortrait, Result.REASON_ILLEGAL_SIZE or Result.REASON_MASK_TRANSVERSE)
        }
        if (h < MIN_TARGET_SIDE_PX) {
            return SizeCheckOutcome(false, isPortrait, Result.REASON_ILLEGAL_SIZE or Result.REASON_MASK_PORTRAIT)
        }
        val maxW = if (isPortrait) {
            windowBounds.width * PORTRAIT_MAX_WIDTH_RATIO
        } else {
            windowBounds.width * LANDSCAPE_MAX_WIDTH_RATIO
        }
        val maxH = if (isPortrait) {
            windowBounds.height * PORTRAIT_MAX_HEIGHT_RATIO
        } else {
            windowBounds.height * LANDSCAPE_MAX_HEIGHT_RATIO
        }
        if (w >= maxW) {
            return SizeCheckOutcome(false, isPortrait, Result.REASON_ILLEGAL_SIZE or Result.REASON_MASK_TRANSVERSE)
        }
        if (h >= maxH) {
            return SizeCheckOutcome(false, isPortrait, Result.REASON_ILLEGAL_SIZE or Result.REASON_MASK_PORTRAIT)
        }
        val windowArea = windowBounds.area
        if (windowArea > 0L && nodeBounds.area > windowArea * MAX_AREA_RATIO) {
            return SizeCheckOutcome(
                false,
                isPortrait,
                Result.REASON_ILLEGAL_SIZE or Result.REASON_MASK_TRANSVERSE or Result.REASON_MASK_PORTRAIT
            )
        }
        return SizeCheckOutcome(true, isPortrait)
    }

    fun isSameVisualButton(a: Bounds, b: Bounds): Boolean {
        if (a.isEmpty || b.isEmpty) return false
        if (a.containsPoint(b.exactCenterX, b.exactCenterY) ||
            b.containsPoint(a.exactCenterX, a.exactCenterY)
        ) {
            return true
        }
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)
        if (interRight <= interLeft || interBottom <= interTop) return false
        val interArea = (interRight - interLeft).toLong() * (interBottom - interTop).toLong()
        val smallerArea = min(a.area, b.area)
        return smallerArea > 0L && interArea * 2L >= smallerArea
    }

    fun <T> selectTarget(candidates: List<CandidateInput<T>>): SelectionResult<T> {
        if (candidates.isEmpty()) {
            return SelectionResult.Failed(Result.REASON_ILLEGAL_TARGET or Result.REASON_MASK_PORTRAIT)
        }

        val valid = mutableListOf<ValidatedCandidate<T>>()
        var bestFailure: FailedEvaluation<T>? = null

        fun recordFailure(
            input: CandidateInput<T>,
            displayText: String?,
            portrait: Boolean?,
            reason: Int,
            priority: Int
        ) {
            val current = bestFailure
            if (current == null || priority > current.priority) {
                bestFailure = FailedEvaluation(input, displayText, portrait, reason, priority)
            }
        }

        for (candidate in candidates) {
            if (!candidate.visibleToUser) {
                recordFailure(candidate, normalizeText(candidate.rawText).ifEmpty { null }, null, Result.REASON_INVISIBLE, 1)
                continue
            }
            if (candidate.editable) {
                recordFailure(candidate, normalizeText(candidate.rawText).ifEmpty { null }, null, Result.REASON_EDITABLE, 2)
                continue
            }

            val displayText: String
            val highConfidence: Boolean
            if (candidate.skipTextCheck) {
                val normalized = normalizeText(candidate.rawText)
                if (normalized.isNotEmpty()) {
                    val lower = normalized.lowercase(Locale.ROOT)
                    if (normalized.length > MAX_TEXT_LENGTH || NEGATIVE_PHRASES.any { lower.contains(it) }) {
                        recordFailure(candidate, normalized, null, Result.REASON_ILLEGAL_TEXT, 3)
                        continue
                    }
                }
                displayText = normalized.ifEmpty { candidate.fallbackLabel ?: "" }
                highConfidence = true
            } else {
                val textOutcome = checkText(candidate.rawText)
                if (!textOutcome.passed) {
                    recordFailure(
                        candidate,
                        textOutcome.normalizedText.ifEmpty { null },
                        null,
                        textOutcome.failReason,
                        3
                    )
                    continue
                }
                displayText = textOutcome.normalizedText
                highConfidence = textOutcome.highConfidence
            }

            val windowBounds = candidate.windowBounds
            if (windowBounds == null || windowBounds.isEmpty) {
                recordFailure(candidate, displayText, null, Result.REASON_ILLEGAL_LOCATION, 4)
                continue
            }
            val portrait = windowBounds.width < windowBounds.height

            val regionOutcome = checkRegion(candidate.bounds, windowBounds)
            if (!regionOutcome.passed) {
                recordFailure(candidate, displayText, portrait, regionOutcome.failReason, 5)
                continue
            }

            val sizeOutcome = checkSize(candidate.bounds, windowBounds)
            if (!sizeOutcome.passed) {
                recordFailure(candidate, displayText, sizeOutcome.portrait, sizeOutcome.failReason, 6)
                continue
            }

            valid.add(
                ValidatedCandidate(
                    input = candidate,
                    displayText = displayText,
                    portrait = sizeOutcome.portrait,
                    windowBounds = windowBounds,
                    highConfidence = highConfidence
                )
            )
        }

        if (valid.isEmpty()) {
            val failure = bestFailure
            return SelectionResult.Failed(
                failReason = failure?.failReason ?: (Result.REASON_ILLEGAL_TARGET or Result.REASON_MASK_PORTRAIT),
                representative = failure
            )
        }

        // Merge overlapping/nested nodes that belong to the same visual button
        // (e.g. container with contentDescription="跳过" + child TextView with text="跳过 5s").
        val groups = mutableListOf<MutableList<ValidatedCandidate<T>>>()
        for (item in valid) {
            val matchingGroups = groups.filter { group ->
                group.any { existing -> isSameVisualButton(existing.input.bounds, item.input.bounds) }
            }
            when (matchingGroups.size) {
                0 -> groups.add(mutableListOf(item))
                1 -> matchingGroups.first().add(item)
                else -> {
                    val primary = matchingGroups.first()
                    primary.add(item)
                    for (i in 1 until matchingGroups.size) {
                        primary.addAll(matchingGroups[i])
                        groups.remove(matchingGroups[i])
                    }
                }
            }
        }

        val representatives = groups.map { pickGroupRepresentative(it) }
        if (representatives.size == 1) {
            return SelectionResult.Selected(representatives.first())
        }

        // If multiple distinct visual buttons exist on screen, only proceed when exactly one
        // carries a strong ad signal (e.g. countdown digit or "广告") to avoid false clicks.
        val highConfidenceReps = representatives.filter { it.highConfidence }
        if (highConfidenceReps.size == 1) {
            return SelectionResult.Selected(highConfidenceReps.first())
        }

        return SelectionResult.Failed(Result.REASON_ILLEGAL_TARGET or Result.REASON_MASK_TRANSVERSE)
    }

    private fun <T> pickGroupRepresentative(group: List<ValidatedCandidate<T>>): ValidatedCandidate<T> {
        return group.sortedWith(
            compareByDescending<ValidatedCandidate<T>> { it.highConfidence }
                .thenByDescending { it.input.fromTextProperty }
                .thenByDescending { it.input.clickable }
                .thenBy { it.input.bounds.area }
        ).first()
    }

    /**
     * Lightweight tree representation used for structural splash-ad fallback detection
     * (e.g. ByteDance/Pangle Canvas-drawn circular skip buttons and UGen virtualNode templates
     * that expose neither text nor contentDescription).
     */
    data class UiNodeSnapshot<T>(
        val payload: T,
        val nodeHash: Int,
        val className: String,
        val viewIdEntry: String?,
        val text: String?,
        val contentDescription: String?,
        val visibleToUser: Boolean,
        val editable: Boolean,
        val clickable: Boolean,
        val bounds: Bounds,
        val childCount: Int,
        val children: List<UiNodeSnapshot<T>> = emptyList()
    )

    data class StructuralMatch<T>(
        val node: UiNodeSnapshot<T>,
        val displayText: String,
        val preferTouchInjection: Boolean
    )

    fun extractViewIdEntry(viewIdResourceName: String?): String? {
        if (viewIdResourceName.isNullOrBlank()) return null
        val slash = viewIdResourceName.lastIndexOf('/')
        return if (slash >= 0 && slash + 1 < viewIdResourceName.length) {
            viewIdResourceName.substring(slash + 1)
        } else {
            viewIdResourceName
        }
    }

    fun isSafeSkipViewId(viewIdEntry: String?, allowGeneric: Boolean): Boolean {
        if (viewIdEntry.isNullOrBlank()) return false
        val lower = viewIdEntry.lowercase(Locale.ROOT)
        if (FALLBACK_AD_SKIP_VIEW_IDS.any { it.equals(lower, ignoreCase = true) }) {
            return true
        }
        if (!allowGeneric) return false
        if (!lower.contains("skip")) return false
        return UNSAFE_SKIP_ID_TOKENS.none { lower.contains(it) }
    }

    fun isSplashAdMarkerText(raw: CharSequence?): Boolean {
        val normalized = normalizeText(raw)
        if (normalized.isEmpty()) return false
        val lower = normalized.lowercase(Locale.ROOT)
        return SPLASH_AD_MARKER_KEYWORDS.any { lower.contains(it) }
    }

    private fun isCornerSkipRegion(
        nodeBounds: Bounds,
        windowBounds: Bounds,
        topOnly: Boolean = false
    ): Boolean {
        if (nodeBounds.isEmpty || windowBounds.isEmpty) return false
        val relCenterX = (nodeBounds.exactCenterX - windowBounds.left) / windowBounds.width.toFloat()
        val relCenterY = (nodeBounds.exactCenterY - windowBounds.top) / windowBounds.height.toFloat()
        if (relCenterX < 0f || relCenterX > 1f || relCenterY < 0f || relCenterY > 1f) return false
        val inHorizontalEdge = relCenterX <= 0.30f || relCenterX >= 0.70f
        val inVerticalCorner = if (topOnly) {
            relCenterY <= 0.32f
        } else {
            relCenterY <= 0.32f || relCenterY >= 0.75f
        }
        return inHorizontalEdge && inVerticalCorner
    }

    private fun isCompactStructuralButton(
        bounds: Bounds,
        windowBounds: Bounds,
        maxWidthRatio: Float = 0.24f,
        maxAspectRatio: Float = 3.0f
    ): Boolean {
        if (bounds.isEmpty || windowBounds.isEmpty) return false
        val w = bounds.width
        val h = bounds.height
        if (w < MIN_STRUCTURAL_SIDE_PX || h < MIN_STRUCTURAL_SIDE_PX) return false
        val shortWindowSide = min(windowBounds.width, windowBounds.height)
        val maxSide = shortWindowSide * maxWidthRatio
        if (w > maxSide || h > maxSide) return false
        val longSide = max(w, h).toFloat()
        val shortSide = min(w, h).toFloat()
        return shortSide > 0f && (longSide / shortSide) <= maxAspectRatio
    }

    private fun <T> subtreeContainsNonSkipActionText(node: UiNodeSnapshot<T>, maxDepth: Int = 3): Boolean {
        val label = normalizeText(node.text ?: node.contentDescription)
        if (label.isNotEmpty() && NON_SKIP_ACTION_TEXTS.any { label.contains(it) }) {
            return true
        }
        if (maxDepth <= 0) return false
        return node.children.any { subtreeContainsNonSkipActionText(it, maxDepth - 1) }
    }

    private fun <T> treeContainsSplashMarker(node: UiNodeSnapshot<T>): Boolean {
        if (node.visibleToUser && (isSplashAdMarkerText(node.text) || isSplashAdMarkerText(node.contentDescription))) {
            return true
        }
        return node.children.any { treeContainsSplashMarker(it) }
    }

    /**
     * Structural fallback for splash ads whose skip button exposes no text/contentDescription
     * (such as ByteDance/Pangle Canvas circular skip views and UGen virtualNode ImageViews)
     * or only a skip resource view ID.
     */
    fun <T> findStructuralSplashSkipTarget(
        root: UiNodeSnapshot<T>,
        windowBounds: Bounds,
        hasSplashAdMarker: Boolean,
        allowGenericSkipId: Boolean
    ): StructuralMatch<T>? {
        if (windowBounds.isEmpty) return null

        // 1. Safe skip viewId candidates (exact ad-SDK IDs always allowed; generic *skip* IDs
        //    allowed when a splash marker is present or during the app-launch splash window).
        val viewIdMatches = mutableListOf<StructuralMatch<T>>()
        collectSafeViewIdMatches(root, windowBounds, hasSplashAdMarker || allowGenericSkipId, viewIdMatches)
        pickUniqueStructuralMatch(viewIdMatches)?.let { return it }

        val confirmedSplash = hasSplashAdMarker || treeContainsSplashMarker(root)
        if (!confirmedSplash) return null

        // 2. Interactive ad sibling: clickable compact View/Layout adjacent to "互动广告" label.
        val interactiveMatches = mutableListOf<StructuralMatch<T>>()
        collectInteractiveAdSiblingMatches(root, windowBounds, interactiveMatches)
        pickUniqueStructuralMatch(interactiveMatches)?.let { return it }

        // 3. ByteDance / Pangle (穿山甲) Canvas-drawn circular android.view.View skip button.
        val csjViewMatches = mutableListOf<StructuralMatch<T>>()
        collectPangleCanvasViewMatches(root, windowBounds, csjViewMatches)
        pickUniqueStructuralMatch(csjViewMatches)?.let { return it }

        // 4. ByteDance / Pangle UGen (virtualNode) or single-child wrapped ImageView skip button.
        val ugenMatches = mutableListOf<StructuralMatch<T>>()
        collectPangleUgenImageMatches(root, windowBounds, inVirtualNode = false, out = ugenMatches)
        pickUniqueStructuralMatch(ugenMatches)?.let { return it }

        return null
    }

    private fun <T> collectSafeViewIdMatches(
        node: UiNodeSnapshot<T>,
        windowBounds: Bounds,
        allowGeneric: Boolean,
        out: MutableList<StructuralMatch<T>>
    ) {
        if (node.visibleToUser && !node.editable && isSafeSkipViewId(node.viewIdEntry, allowGeneric)) {
            val label = normalizeText(node.text ?: node.contentDescription)
            val labelLower = label.lowercase(Locale.ROOT)
            val labelSafe = label.isEmpty() || (
                label.length <= MAX_TEXT_LENGTH &&
                    NEGATIVE_PHRASES.none { labelLower.contains(it) } &&
                    NON_SKIP_ACTION_TEXTS.none { label.contains(it) }
                )
            if (labelSafe &&
                checkRegion(node.bounds, windowBounds).passed &&
                checkSize(node.bounds, windowBounds).passed
            ) {
                val display = label.ifEmpty { "[id:${node.viewIdEntry}]" }
                out.add(StructuralMatch(node = node, displayText = display, preferTouchInjection = false))
            }
        }
        for (child in node.children) {
            collectSafeViewIdMatches(child, windowBounds, allowGeneric, out)
        }
    }

    private fun <T> collectInteractiveAdSiblingMatches(
        parent: UiNodeSnapshot<T>,
        windowBounds: Bounds,
        out: MutableList<StructuralMatch<T>>
    ) {
        val children = parent.children
        for (i in children.indices) {
            val child = children[i]
            val label = normalizeText(child.text ?: child.contentDescription)
            if (child.visibleToUser && label.startsWith("互动广告")) {
                for (offset in 1..2) {
                    val siblingIndex = i + offset
                    if (siblingIndex >= children.size) break
                    val sibling = children[siblingIndex]
                    if (!sibling.visibleToUser || sibling.editable || !sibling.clickable) continue
                    if (sibling.childCount > 2) continue
                    val cls = sibling.className
                    if (!cls.endsWith("View") && !cls.endsWith("Layout")) continue
                    if (!checkRegion(sibling.bounds, windowBounds).passed) continue
                    if (!checkSize(sibling.bounds, windowBounds).passed) continue
                    if (subtreeContainsNonSkipActionText(sibling, maxDepth = 2)) continue
                    out.add(StructuralMatch(node = sibling, displayText = "[sdk:interactive_ad]", preferTouchInjection = true))
                }
            }
            collectInteractiveAdSiblingMatches(child, windowBounds, out)
        }
    }

    private fun <T> collectPangleCanvasViewMatches(
        parent: UiNodeSnapshot<T>,
        windowBounds: Bounds,
        out: MutableList<StructuralMatch<T>>
    ) {
        val parentBlank = parent.text.isNullOrBlank() && parent.contentDescription.isNullOrBlank()
        val parentClass = parent.className
        val parentIsContainer = parentClass.endsWith("FrameLayout") ||
            parentClass.endsWith("RelativeLayout") ||
            parentClass.endsWith("ViewGroup")

        val children = parent.children
        if (parentBlank && parentIsContainer && children.size >= 2) {
            val lastChild = children.lastOrNull()
            val lastIsLeafTextView = lastChild != null &&
                lastChild.className.endsWith(".TextView") &&
                lastChild.childCount == 0

            for (i in children.indices) {
                val child = children[i]
                if (child.className != "android.view.View") continue
                if (!child.visibleToUser || child.editable || !child.clickable) continue
                if (child.childCount != 0) continue
                if (!child.text.isNullOrBlank() || !child.contentDescription.isNullOrBlank()) continue
                if (!isCompactStructuralButton(child.bounds, windowBounds)) continue
                if (!isCornerSkipRegion(child.bounds, windowBounds, topOnly = false)) continue

                val hasTextSibling = lastIsLeafTextView ||
                    (i + 1 < children.size && children[i + 1].className.endsWith(".TextView")) ||
                    (i + 2 < children.size && children[i + 2].className.endsWith(".TextView")) ||
                    (i - 1 >= 0 && children[i - 1].className.endsWith(".TextView"))
                val hasFrameSibling = children.any { it !== child && it.className.endsWith("FrameLayout") }

                if (hasTextSibling || (children.size >= 3 && hasFrameSibling)) {
                    out.add(StructuralMatch(node = child, displayText = "[sdk:csj_view]", preferTouchInjection = true))
                }
            }
        }

        for (child in children) {
            collectPangleCanvasViewMatches(child, windowBounds, out)
        }
    }

    private fun <T> collectPangleUgenImageMatches(
        grandparent: UiNodeSnapshot<T>,
        windowBounds: Bounds,
        inVirtualNode: Boolean,
        out: MutableList<StructuralMatch<T>>
    ) {
        val nowInVirtualNode = inVirtualNode || grandparent.contentDescription == "virtualNode"
        val grandparentWide = grandparent.bounds.width >= windowBounds.width * 0.65f
        val grandparentCompactSingleWrapper = grandparent.childCount == 1 &&
            grandparent.children.size == 1 &&
            isCompactStructuralButton(grandparent.bounds, windowBounds, maxWidthRatio = 0.28f, maxAspectRatio = 2.5f) &&
            !subtreeContainsNonSkipActionText(grandparent, maxDepth = 2)

        for (parent in grandparent.children) {
            val parentNowInVirtualNode = nowInVirtualNode || parent.contentDescription == "virtualNode"
            val parentCompact = parent.childCount == 1 &&
                parent.children.size == 1 &&
                isCompactStructuralButton(parent.bounds, windowBounds, maxWidthRatio = 0.26f, maxAspectRatio = 2.5f)

            if (parentCompact &&
                (grandparentWide || grandparentCompactSingleWrapper) &&
                !subtreeContainsNonSkipActionText(parent, maxDepth = 1)
            ) {
                val leaf = parent.children.first()
                val leafIsIconOrView = leaf.className.endsWith(".ImageView") || leaf.className == "android.view.View"
                if (leafIsIconOrView &&
                    leaf.visibleToUser &&
                    !leaf.editable &&
                    leaf.childCount == 0 &&
                    leaf.text.isNullOrBlank() &&
                    leaf.contentDescription.isNullOrBlank() &&
                    isCompactStructuralButton(leaf.bounds, windowBounds, maxWidthRatio = 0.24f, maxAspectRatio = 2.5f) &&
                    isCornerSkipRegion(leaf.bounds, windowBounds, topOnly = true)
                ) {
                    // Require either ByteDance virtualNode ancestry or an explicit clickable/View target.
                    if (parentNowInVirtualNode || leaf.clickable || parent.clickable || grandparent.clickable) {
                        val tag = if (parentNowInVirtualNode) "[sdk:csj_ugen]" else "[sdk:splash_icon]"
                        out.add(StructuralMatch(node = leaf, displayText = tag, preferTouchInjection = true))
                    }
                }
            }

            collectPangleUgenImageMatches(parent, windowBounds, nowInVirtualNode, out)
        }
    }

    private fun <T> pickUniqueStructuralMatch(matches: List<StructuralMatch<T>>): StructuralMatch<T>? {
        if (matches.isEmpty()) return null
        val groups = mutableListOf<MutableList<StructuralMatch<T>>>()
        for (item in matches) {
            val existing = groups.firstOrNull { group ->
                group.any { isSameVisualButton(it.node.bounds, item.node.bounds) }
            }
            if (existing != null) {
                existing.add(item)
            } else {
                groups.add(mutableListOf(item))
            }
        }
        if (groups.size != 1) return null
        return groups.first().minByOrNull { it.node.bounds.area }
    }

    /**
     * Tracks recent click attempts to:
     * 1. Prevent rapid duplicate clicks while an ad is animating out.
     * 2. Automatically escalate from accessibility ACTION_CLICK to touch injection if the same
     *    skip button stays on screen after an ACTION_CLICK attempt.
     * 3. Avoid infinite click loops on unskippable targets and avoid double-counting retries.
     */
    class ClickTracker(
        private val throttleWindowMs: Long = 300L,
        private val sameTargetWindowMs: Long = 2500L,
        private val sameAppRecountIntervalMs: Long = 5000L,
        private val maxAttemptsPerTarget: Int = 3,
        private val sameTargetCenterTolerancePx: Float = 48f
    ) {
        private data class AttemptState(
            val pkgName: String,
            val bounds: Bounds,
            val timestampMs: Long,
            val usedTouchInjection: Boolean,
            val attempts: Int
        )

        sealed class Directive {
            object Throttle : Directive()
            data class Click(val forceTouchInjection: Boolean, val isRetry: Boolean) : Directive()
        }

        private var lastAttempt: AttemptState? = null
        private var lastCountedPkg: String? = null
        private var lastCountedTimestampMs: Long = 0L

        fun onPackageChanged(newPkgName: String) {
            if (lastAttempt != null && lastAttempt?.pkgName != newPkgName) {
                lastAttempt = null
            }
            if (lastCountedPkg != null && lastCountedPkg != newPkgName) {
                lastCountedPkg = null
            }
        }

        fun evaluate(pkgName: String, bounds: Bounds, nowMs: Long): Directive {
            val prev = lastAttempt
            if (prev != null && isSameTarget(prev, pkgName, bounds, nowMs)) {
                val elapsed = nowMs - prev.timestampMs
                if (elapsed < throttleWindowMs) {
                    return Directive.Throttle
                }
                if (prev.attempts >= maxAttemptsPerTarget) {
                    return Directive.Throttle
                }
                // Escalate to touch injection if the previous attempt was ACTION_CLICK (which may
                // have been ignored by an ad SDK using OnTouchListener) or on further retries.
                val forceTouch = !prev.usedTouchInjection || prev.attempts >= 1
                return Directive.Click(forceTouchInjection = forceTouch, isRetry = true)
            }
            return Directive.Click(forceTouchInjection = false, isRetry = false)
        }

        /**
         * Records a completed click attempt and returns `true` if this skip should be counted
         * in statistics/records (false for retries of the same ad).
         */
        fun recordAttempt(
            pkgName: String,
            bounds: Bounds,
            nowMs: Long,
            usedTouchInjection: Boolean,
            isRetry: Boolean
        ): Boolean {
            val prev = lastAttempt
            val nextAttempts = if (isRetry && prev != null && prev.pkgName == pkgName) {
                prev.attempts + 1
            } else {
                1
            }
            lastAttempt = AttemptState(
                pkgName = pkgName,
                bounds = bounds,
                timestampMs = nowMs,
                usedTouchInjection = usedTouchInjection,
                attempts = nextAttempts
            )
            if (isRetry) return false
            val shouldCount = pkgName != lastCountedPkg ||
                    (nowMs - lastCountedTimestampMs) > sameAppRecountIntervalMs
            if (shouldCount) {
                lastCountedPkg = pkgName
                lastCountedTimestampMs = nowMs
            }
            return shouldCount
        }

        private fun isSameTarget(prev: AttemptState, pkgName: String, bounds: Bounds, nowMs: Long): Boolean {
            if (prev.pkgName != pkgName) return false
            val elapsed = nowMs - prev.timestampMs
            if (elapsed < 0L || elapsed > sameTargetWindowMs) return false
            val dx = abs(prev.bounds.exactCenterX - bounds.exactCenterX)
            val dy = abs(prev.bounds.exactCenterY - bounds.exactCenterY)
            return dx <= sameTargetCenterTolerancePx && dy <= sameTargetCenterTolerancePx
        }
    }
}
