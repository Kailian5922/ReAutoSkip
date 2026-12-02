package top.xjunz.automator

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.app.UiAutomationConnection
import android.app.UiAutomationHidden
import android.content.pm.IPackageManager
import android.graphics.Rect
import android.os.*
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.SEEK_SET
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.rikka.tools.refine.Refine
import rikka.shizuku.SystemServiceHelper
import top.xjunz.automator.model.Result
import top.xjunz.automator.util.Records
import top.xjunz.automator.util.SkipRuleEngine
import top.xjunz.automator.util.formatCurrentTime
import java.io.*
import java.util.*
import kotlin.system.exitProcess


/**
 * The implementation of [IAutomatorConnection]. This class is expected to be executed in a privileged
 * process, e.g. shell and su, to perform functions normally.
 *
 * @see IAutomatorConnection
 *
 * @author xjunz 2021/6/22 23:01
 */
class AutomatorConnection : IAutomatorConnection.Stub() {

    companion object {
        private const val APPLICATION_ID = "top.xjunz.automator"
        private const val SHIZUKU_MANAGER_ID = "moe.shizuku.privileged.api"
        private const val MAX_ANCESTOR_CLICK_DEPTH = 3
        private const val ROOT_FALLBACK_INTERVAL_MS = 150L
        private const val TOUCH_CLICK_DURATION_MS = 30L
        const val TAG = "automator"
        const val MAX_RECORD_COUNT: Short = 500
        val SKIP_KEYWORD: Array<String> = SkipRuleEngine.SEARCH_KEYWORDS
    }

    private enum class RootCheckStatus {
        CLICKED,
        THROTTLED,
        NOT_FOUND
    }

    private lateinit var uiAutomationHidden: UiAutomationHidden
    private val uiAutomation by lazy {
        Refine.unsafeCast<UiAutomation>(uiAutomationHidden)
    }
    private val handlerThread = HandlerThread("AutomatorHandlerThread")
    private val handler by lazy {
        Handler(handlerThread.looper)
    }
    private var serviceStartTimestamp = -1L
    private var skippingCount = -1
    private var countFileDescriptor: ParcelFileDescriptor? = null
    private var logFileDescriptor: ParcelFileDescriptor? = null
    private var recordFileDescriptor: ParcelFileDescriptor? = null
    private val recordQueue = LinkedList<String>()
    private var firstCheckRecordIndex = -1
    private val records by lazy {
        Records(recordFileDescriptor!!.fileDescriptor)
    }
    private var monitoring: Boolean = false

    init {
        try {
            log("========Start Connecting========")
            log(sayHello())
            handlerThread.start()
            uiAutomationHidden = UiAutomationHidden(handlerThread.looper, UiAutomationConnection())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                uiAutomationHidden.connect(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            } else {
                log("Marshmallow don't support FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES")
                uiAutomationHidden.connect()
            }
            log("The UiAutomation is connected at ${formatCurrentTime()}")
        } catch (t: Throwable) {
            dumpError(t)
            exitProcess(0)
        }
    }

    private val launcherName: String? by lazy {
        runCatching {
            IPackageManager.Stub.asInterface(SystemServiceHelper.getSystemService("package"))
                ?.getHomeActivities(arrayListOf())?.packageName
        }.onFailure {
            log("Failed to resolve launcher package: ${it.message}")
        }.getOrNull()
    }

    private fun isIgnoredPackage(packageName: String?): Boolean {
        if (packageName.isNullOrEmpty()) return true
        //ignore the launcher app
        if (packageName == launcherName) return true
        //ignore the android framework
        if (packageName == "android") return true
        //ignore android build-in apps
        if (packageName.startsWith("com.android")) return true
        //ignore the host app
        if (packageName == APPLICATION_ID) return true
        //ignore Shizuku manager to avoid clicking our own app label ("自动跳过") inside its list
        if (packageName == SHIZUKU_MANAGER_ID) return true
        return false
    }

    private fun log(any: Any?, queued: Boolean = true) {
        (any?.toString() ?: "null").let {
            Log.i(TAG, it)
            if (queued) {
                recordQueue.add(it)
                if (recordQueue.size > MAX_RECORD_COUNT) {
                    if (firstCheckRecordIndex >= 0) {
                        //truncate check result records
                        recordQueue.removeAt(firstCheckRecordIndex)
                    } else {
                        recordQueue.removeFirst()
                    }
                }
            }
        }
    }

    private fun dumpResult(result: Result, queued: Boolean) {
        if (firstCheckRecordIndex == -1) firstCheckRecordIndex = recordQueue.size
        val sb = StringBuilder()
        sb.append("========Check Result========")
            .append("\ntimestamp: ${formatCurrentTime()}")
            .append("\nresult: $result")
        if (result.passed) {
            val injectType = if (result.getInjectionType() == Result.INJECTION_ACTION) "action" else "event"
            sb.append("\nskip: count=$skippingCount, injection type=$injectType")
        }
        log(sb.toString(), queued)
    }

    private fun dumpError(t: Throwable) {
        log("========Error Occurred========")
        log(t.stackTraceToString())
    }

    private fun safeRootInActiveWindow(): AccessibilityNodeInfo? {
        return runCatching { uiAutomation.rootInActiveWindow }.getOrNull()
    }

    override fun startMonitoring() {
        val clickTracker = SkipRuleEngine.ClickTracker()
        var lastEventPkgName: String? = null
        var lastRootFallbackTimeMs = 0L

        val serviceInfo = (uiAutomation.serviceInfo ?: AccessibilityServiceInfo()).apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            flags = flags or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        uiAutomation.serviceInfo = serviceInfo
        checkResult = Result()
        uiAutomation.setOnAccessibilityEventListener listener@{ event ->
            try {
                val eventType = event.eventType
                val eventSource = runCatching { event.source }.getOrNull()
                val now = SystemClock.uptimeMillis()

                var activeRoot: AccessibilityNodeInfo? = null
                val eventPkg = event.packageName?.toString()
                    ?: eventSource?.packageName?.toString()
                    ?: run {
                        activeRoot = safeRootInActiveWindow()
                        activeRoot?.packageName?.toString()
                    }

                if (eventPkg != null && eventPkg != lastEventPkgName) {
                    clickTracker.onPackageChanged(eventPkg)
                    lastEventPkgName = eventPkg
                }

                checkResult.reset()
                if (!isIgnoredPackage(eventPkg)) {
                    val isWindowTransition = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                            eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                    var status = RootCheckStatus.NOT_FOUND

                    // Fast path for content updates: inspect the changed subtree first.
                    if (!isWindowTransition && eventSource != null) {
                        status = checkRoot(eventSource, checkResult.apply { reset() }, true, clickTracker, now)
                    }

                    // Always inspect the active window root on window transitions (and periodically
                    // as fallback on content updates) so static ads and sibling skip buttons are found.
                    if (status == RootCheckStatus.NOT_FOUND &&
                        (isWindowTransition || eventSource == null || now - lastRootFallbackTimeMs >= ROOT_FALLBACK_INTERVAL_MS)
                    ) {
                        val root = activeRoot ?: safeRootInActiveWindow().also { activeRoot = it }
                        if (root != null) {
                            val rootPkg = root.packageName?.toString()
                            if (!isIgnoredPackage(rootPkg)) {
                                if (rootPkg != null && rootPkg != lastEventPkgName) {
                                    clickTracker.onPackageChanged(rootPkg)
                                    lastEventPkgName = rootPkg
                                }
                                lastRootFallbackTimeMs = now
                                status = checkRoot(root, checkResult.apply { reset() }, true, clickTracker, now)
                            }
                        }
                    }

                    // On window transitions, also inspect top application overlay/dialog windows.
                    if (status == RootCheckStatus.NOT_FOUND && isWindowTransition) {
                        checkOverlayApplicationWindows(activeRoot, checkResult, clickTracker, now)
                    }
                }

                //should dump result after incrementing skipping count, cuz we need to
                //dump the latest count
                val reason = checkResult.getReason()
                if (checkResult.passed || (reason != Result.REASON_ILLEGAL_TARGET && reason != Result.REASON_NONE)) {
                    //dump only when the result is distinct
                    if (lastResultHash != checkResult.hashCode()) {
                        dumpResult(checkResult, true)
                        lastResultHash = checkResult.hashCode()
                    }
                }
            } catch (t: Throwable) {
                checkResult.maskReason(Result.REASON_ERROR)
                dumpError(t)
            } finally {
                runCatching { event.recycle() }
            }
        }
        serviceStartTimestamp = System.currentTimeMillis()
        monitoring = true
        log("The monitoring is started at ${formatCurrentTime()}")
    }

    private fun checkOverlayApplicationWindows(
        alreadyCheckedRoot: AccessibilityNodeInfo?,
        result: Result,
        clickTracker: SkipRuleEngine.ClickTracker,
        nowMs: Long
    ): RootCheckStatus {
        val windows = runCatching { uiAutomation.windows }.getOrNull() ?: return RootCheckStatus.NOT_FOUND
        var inspected = 0
        for (window in windows.sortedByDescending { it.layer }) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = runCatching { window.root }.getOrNull() ?: continue
            if (root == alreadyCheckedRoot) continue
            val pkg = root.packageName?.toString()
            if (isIgnoredPackage(pkg)) continue
            val status = checkRoot(root, result.apply { reset() }, true, clickTracker, nowMs)
            if (status != RootCheckStatus.NOT_FOUND) return status
            inspected++
            if (inspected >= 2) break
        }
        return RootCheckStatus.NOT_FOUND
    }

    override fun isMonitoring() = monitoring

    override fun sayHello() = "Hello from the remote service! My uid is ${Os.geteuid()} & my pid is ${Os.getpid()}"

    override fun getStartTimestamp() = serviceStartTimestamp

    override fun getPid() = Os.getpid()

    override fun getSkippingCount() = skippingCount

    override fun setFileDescriptors(pfds: Array<ParcelFileDescriptor>?) {
        check(pfds != null && pfds.size == 3)
        countFileDescriptor = pfds[0]
        checkNotNull(countFileDescriptor)
        logFileDescriptor = pfds[1]
        checkNotNull(logFileDescriptor)
        recordFileDescriptor = pfds[2]
        checkNotNull(recordFileDescriptor)
        log("File descriptors received")
        try {
            FileInputStream(countFileDescriptor!!.fileDescriptor).bufferedReader().useLines {
                skippingCount = it.firstOrNull()?.toIntOrNull() ?: 0
                log("The skipping count parsed: $skippingCount")
            }
            records.parse().getRecordCount().also {
                if (skippingCount != it) {
                    skippingCount = it
                    log("Skipping count inconsistency detected! Reassign the skipping count to $it")
                }
            }
            log("The record file parsed")
        } catch (t: Throwable) {
            if (t is Records.ParseException) {
                log(t.message)
            } else {
                dumpError(t)
            }
        }
    }

    override fun setBasicEnvInfo(info: String?) = log(info)

    override fun setSkippingCount(count: Int) {
        check(count > -1)
        skippingCount = count
    }

    /**
     * A result instance for monitoring to avoid frequent object allocations.
     */
    private lateinit var checkResult: Result

    /**
     * The hashcode record of the last check [Result].
     */
    private var lastResultHash = -1

    /**
     * Launch a standalone check.
     *
     * @param listener a listener to be notified the result
     */
    override fun standaloneCheck(listener: OnCheckResultListener) {
        handler.post {
            val standaloneResult = Result()
            try {
                val root = safeRootInActiveWindow()
                if (root != null) {
                    checkRoot(root, standaloneResult, inject = false, clickTracker = null, nowMs = SystemClock.uptimeMillis())
                } else {
                    standaloneResult.maskReason(Result.REASON_NONE)
                }
            } catch (t: Throwable) {
                dumpError(t)
                standaloneResult.maskReason(Result.REASON_ERROR)
            } finally {
                //dump the result before calling the listener, cuz a marshall of result would
                //recycle the node, hence, we could not dump it any more.
                dumpResult(standaloneResult, !standaloneResult.passed)
                listener.onCheckResult(standaloneResult)
            }
        }
    }

    override fun getRecords() = records.asList()

    /**
     * Inject a mock finger click event via [UiAutomation.injectInputEvent] into a specific [rect],
     * corresponding to [Result.INJECTION_EVENT].
     */
    private fun injectFingerClickEvent(rect: Rect): Boolean {
        val x = rect.exactCenterX()
        val y = rect.exactCenterY()
        val downTime = SystemClock.uptimeMillis()
        val downAction = MotionEvent.obtain(
            downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0
        ).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        val downOk = try {
            uiAutomation.injectInputEvent(downAction, true)
        } finally {
            downAction.recycle()
        }
        if (!downOk) return false
        // Brief realistic press duration so ad SDKs do not ignore 0ms synthetic taps.
        SystemClock.sleep(TOUCH_CLICK_DURATION_MS)
        val upTime = SystemClock.uptimeMillis().coerceAtLeast(downTime + 15L)
        val upAction = MotionEvent.obtain(
            downTime, upTime, MotionEvent.ACTION_UP, x, y, 0
        ).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        return try {
            uiAutomation.injectInputEvent(upAction, true)
        } finally {
            upAction.recycle()
        }
    }

    private fun isAllowedWindowType(node: AccessibilityNodeInfo): Boolean {
        val window = runCatching { node.window }.getOrNull() ?: return true
        return window.type == AccessibilityWindowInfo.TYPE_APPLICATION
    }

    private fun resolveWindowBounds(
        node: AccessibilityNodeInfo,
        root: AccessibilityNodeInfo
    ): Rect? {
        val rect = Rect()
        runCatching {
            node.window?.getBoundsInScreen(rect)
        }
        if (!rect.isEmpty) return rect
        runCatching {
            root.getBoundsInScreen(rect)
        }
        if (!rect.isEmpty) return rect
        var current: AccessibilityNodeInfo? = runCatching { node.parent }.getOrNull()
        var top: AccessibilityNodeInfo? = null
        var depth = 0
        while (current != null && depth < 32) {
            val cur = current
            top = cur
            current = runCatching { cur.parent }.getOrNull()
            depth++
        }
        top?.let {
            runCatching { it.getBoundsInScreen(rect) }
        }
        return rect.takeIf { !it.isEmpty }
    }

    private fun findAdjacentCountdownSibling(
        node: AccessibilityNodeInfo,
        windowBounds: SkipRuleEngine.Bounds
    ): String? {
        val parent = runCatching { node.parent }.getOrNull() ?: return null
        val childCount = parent.childCount
        if (childCount !in 2..3) return null
        val parentRect = Rect().also { runCatching { parent.getBoundsInScreen(it) } }
        if (!SkipRuleEngine.checkSize(parentRect.toBounds(), windowBounds).passed) return null
        for (i in 0 until childCount) {
            val child = runCatching { parent.getChild(i) }.getOrNull() ?: continue
            if (child == node || !child.isVisibleToUser) continue
            val siblingLabel = child.text?.takeIf { it.isNotBlank() }
                ?: child.contentDescription?.takeIf { it.isNotBlank() }
                ?: continue
            if (SkipRuleEngine.isPureCountdownText(siblingLabel)) {
                return SkipRuleEngine.normalizeText(siblingLabel)
            }
        }
        return null
    }

    private fun collectTextCandidates(
        root: AccessibilityNodeInfo
    ): List<SkipRuleEngine.CandidateInput<AccessibilityNodeInfo>> {
        val uniqueNodes = LinkedHashSet<AccessibilityNodeInfo>()
        for (keyword in SkipRuleEngine.SEARCH_KEYWORDS) {
            val found = runCatching { root.findAccessibilityNodeInfosByText(keyword) }.getOrNull()
            if (!found.isNullOrEmpty()) {
                uniqueNodes.addAll(found)
            }
        }
        if (uniqueNodes.isEmpty()) return emptyList()

        val candidates = ArrayList<SkipRuleEngine.CandidateInput<AccessibilityNodeInfo>>(uniqueNodes.size)
        for (node in uniqueNodes) {
            if (!isAllowedWindowType(node)) continue
            val textProp = node.text?.takeIf { it.isNotBlank() }
            val contentDesc = node.contentDescription?.takeIf { it.isNotBlank() }
            var rawLabel: CharSequence? = textProp ?: contentDesc
            val fromTextProp = textProp != null

            val windowRect = resolveWindowBounds(node, root)
            val windowBounds = windowRect?.toBounds()

            // Pair bare "关闭"/"關閉" with a sibling countdown node inside a compact button container.
            if (rawLabel != null && windowBounds != null && SkipRuleEngine.isBareCloseText(rawLabel)) {
                val siblingCountdown = findAdjacentCountdownSibling(node, windowBounds)
                if (siblingCountdown != null) {
                    rawLabel = "${SkipRuleEngine.normalizeText(rawLabel)} $siblingCountdown"
                }
            }

            val nodeRect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
            candidates.add(
                SkipRuleEngine.CandidateInput(
                    payload = node,
                    nodeHash = node.hashCode(),
                    visibleToUser = node.isVisibleToUser,
                    editable = node.isEditable,
                    rawText = rawLabel,
                    fromTextProperty = fromTextProp,
                    skipTextCheck = false,
                    clickable = node.isClickable,
                    bounds = nodeRect.toBounds(),
                    windowBounds = windowBounds
                )
            )
        }
        return candidates
    }

    private fun collectFallbackViewIdCandidates(
        root: AccessibilityNodeInfo,
        pkgName: String
    ): List<SkipRuleEngine.CandidateInput<AccessibilityNodeInfo>> {
        val uniqueNodes = LinkedHashMap<AccessibilityNodeInfo, String>()
        for (idEntry in SkipRuleEngine.FALLBACK_AD_SKIP_VIEW_IDS) {
            val fullId = "$pkgName:id/$idEntry"
            val found = runCatching { root.findAccessibilityNodeInfosByViewId(fullId) }.getOrNull()
            if (!found.isNullOrEmpty()) {
                for (node in found) {
                    uniqueNodes.putIfAbsent(node, idEntry)
                }
            }
        }
        if (uniqueNodes.isEmpty()) return emptyList()

        val candidates = ArrayList<SkipRuleEngine.CandidateInput<AccessibilityNodeInfo>>(uniqueNodes.size)
        for ((node, idEntry) in uniqueNodes) {
            if (!isAllowedWindowType(node)) continue
            val textProp = node.text?.takeIf { it.isNotBlank() }
            val contentDesc = node.contentDescription?.takeIf { it.isNotBlank() }
            val rawLabel: CharSequence? = textProp ?: contentDesc
            val windowBounds = resolveWindowBounds(node, root)?.toBounds()
            val nodeRect = Rect().also { runCatching { node.getBoundsInScreen(it) } }
            candidates.add(
                SkipRuleEngine.CandidateInput(
                    payload = node,
                    nodeHash = node.hashCode(),
                    visibleToUser = node.isVisibleToUser,
                    editable = node.isEditable,
                    rawText = rawLabel,
                    fromTextProperty = textProp != null,
                    skipTextCheck = true,
                    fallbackLabel = "[id:$idEntry]",
                    clickable = node.isClickable,
                    bounds = nodeRect.toBounds(),
                    windowBounds = windowBounds
                )
            )
        }
        return candidates
    }

    private fun findClickableAncestor(
        node: AccessibilityNodeInfo,
        windowBounds: SkipRuleEngine.Bounds
    ): Pair<AccessibilityNodeInfo, Rect>? {
        var current: AccessibilityNodeInfo? = runCatching { node.parent }.getOrNull()
        var depth = 0
        while (current != null && depth < MAX_ANCESTOR_CLICK_DEPTH) {
            val cur = current
            val ancestorRect = Rect().also { runCatching { cur.getBoundsInScreen(it) } }
            if (cur.isClickable && SkipRuleEngine.checkSize(ancestorRect.toBounds(), windowBounds).passed) {
                return cur to ancestorRect
            }
            current = runCatching { cur.parent }.getOrNull()
            depth++
        }
        return null
    }

    /**
     * Check whether [root] contains a valid ad-skip target and optionally click it.
     *
     * @param root the node subtree or window root to inspect
     * @param result the result object populated with check metadata
     * @param inject should inject click to the detected legal target or not
     * @param clickTracker optional cooldown/escalation tracker for live monitoring
     * @param nowMs current uptime milliseconds
     */
    private fun checkRoot(
        root: AccessibilityNodeInfo,
        result: Result,
        inject: Boolean,
        clickTracker: SkipRuleEngine.ClickTracker?,
        nowMs: Long
    ): RootCheckStatus {
        if (!isAllowedWindowType(root)) {
            result.maskReason(Result.REASON_ILLEGAL_TARGET or Result.REASON_MASK_PORTRAIT)
            return RootCheckStatus.NOT_FOUND
        }
        val pkgName = root.packageName?.toString()
        result.pkgName = pkgName

        val textCandidates = collectTextCandidates(root)
        var selection = SkipRuleEngine.selectTarget(textCandidates)

        // Fallback to well-known ad-SDK view IDs (e.g. Canvas-drawn skip buttons without text).
        if (selection !is SkipRuleEngine.SelectionResult.Selected && !pkgName.isNullOrEmpty()) {
            val idCandidates = collectFallbackViewIdCandidates(root, pkgName)
            if (idCandidates.isNotEmpty()) {
                val idSelection = SkipRuleEngine.selectTarget(idCandidates)
                if (idSelection is SkipRuleEngine.SelectionResult.Selected) {
                    selection = idSelection
                }
            }
        }

        return when (selection) {
            is SkipRuleEngine.SelectionResult.Failed -> {
                selection.representative?.let { rep ->
                    result.nodeHash = rep.input.nodeHash
                    result.text = rep.displayText
                    result.bounds = rep.input.bounds.toRect()
                    result.portrait = rep.portrait
                }
                result.maskReason(selection.failReason)
                RootCheckStatus.NOT_FOUND
            }
            is SkipRuleEngine.SelectionResult.Selected -> {
                handleSelectedCandidate(selection.candidate, pkgName, result, inject, clickTracker, nowMs)
            }
        }
    }

    private fun handleSelectedCandidate(
        validated: SkipRuleEngine.ValidatedCandidate<AccessibilityNodeInfo>,
        pkgName: String?,
        result: Result,
        inject: Boolean,
        clickTracker: SkipRuleEngine.ClickTracker?,
        nowMs: Long
    ): RootCheckStatus {
        val node = validated.input.payload
        val nodeRect = validated.input.bounds.toRect()
        result.pkgName = pkgName
        result.nodeHash = validated.input.nodeHash
        result.text = validated.displayText.replace(';', ',')
        result.portrait = validated.portrait
        result.bounds = nodeRect

        val clickableNode: AccessibilityNodeInfo?
        val clickRect: Rect
        if (node.isClickable) {
            clickableNode = node
            clickRect = nodeRect
        } else {
            result.maskReason(Result.REASON_MASK_NOT_CLICKABLE)
            val ancestor = findClickableAncestor(node, validated.windowBounds)
            if (ancestor != null) {
                clickableNode = ancestor.first
                clickRect = ancestor.second
                result.parentBounds = ancestor.second
                result.bounds = ancestor.second
            } else {
                clickableNode = null
                clickRect = nodeRect
                runCatching { node.parent }.getOrNull()?.let { parent ->
                    result.parentBounds = Rect().also { runCatching { parent.getBoundsInScreen(it) } }
                }
                result.maskReason(Result.REASON_MASK_PARENT)
            }
        }

        if (!inject) {
            result.passed = true
            return RootCheckStatus.CLICKED
        }

        val resolvedPkg = pkgName ?: ""
        val directive = clickTracker?.evaluate(resolvedPkg, clickRect.toBounds(), nowMs)
            ?: SkipRuleEngine.ClickTracker.Directive.Click(forceTouchInjection = false, isRetry = false)

        if (directive is SkipRuleEngine.ClickTracker.Directive.Throttle) {
            result.reset()
            return RootCheckStatus.THROTTLED
        }

        val clickDirective = directive as SkipRuleEngine.ClickTracker.Directive.Click
        var usedTouch = false
        if (!clickDirective.forceTouchInjection && clickableNode != null) {
            val actionSucceeded = runCatching {
                clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }.getOrDefault(false)
            if (!actionSucceeded) {
                result.maskReason(Result.REASON_MASK_NOT_CLICKABLE or Result.REASON_MASK_PARENT)
                injectFingerClickEvent(clickRect)
                usedTouch = true
            }
        } else {
            result.maskReason(Result.REASON_MASK_NOT_CLICKABLE or Result.REASON_MASK_PARENT)
            injectFingerClickEvent(clickRect)
            usedTouch = true
        }

        result.passed = true
        val shouldCount = clickTracker?.recordAttempt(
            pkgName = resolvedPkg,
            bounds = clickRect.toBounds(),
            nowMs = nowMs,
            usedTouchInjection = usedTouch,
            isRetry = clickDirective.isRetry
        ) ?: true
        if (shouldCount) {
            skippingCount++
            records.putResult(result)
        }
        return RootCheckStatus.CLICKED
    }

    private fun Rect.toBounds(): SkipRuleEngine.Bounds =
        SkipRuleEngine.Bounds(left, top, right, bottom)

    private fun SkipRuleEngine.Bounds.toRect(): Rect =
        Rect(left, top, right, bottom)

    /**
     * Truncate the file's length to 0 and seek its r/w position to 0, namely, clear its content.
     */
    private fun truncate(pfd: ParcelFileDescriptor) {
        try {
            Os.ftruncate(pfd.fileDescriptor, 0)
            Os.lseek(pfd.fileDescriptor, 0, SEEK_SET)
        } catch (e: ErrnoException) {
            dumpError(e)
        }
    }

    init {
        Runtime.getRuntime().addShutdownHook(Thread {
            log("Service is dead at ${formatCurrentTime()}. Goodbye, world!")
            persistSkippingCount()
            persistRecords()
            persistLog()
        })
    }

    override fun persistLog() {
        if (recordQueue.size != 0) logFileDescriptor?.run {
            truncate(this)
            FileOutputStream(fileDescriptor).bufferedWriter().use { writer ->
                recordQueue.forEach {
                    writer.write(it)
                    writer.newLine()
                }
                writer.flush()
            }
        }
    }

    private fun persistSkippingCount() {
        if (skippingCount != -1) {
            countFileDescriptor?.run {
                truncate(this)
                ParcelFileDescriptor.AutoCloseOutputStream(this).bufferedWriter().use {
                    it.write(skippingCount.toString())
                    it.flush()
                }
            }
        }
    }

    private fun persistRecords() {
        recordFileDescriptor?.run {
            if (!records.isEmpty()) {
                truncate(this)
                ParcelFileDescriptor.AutoCloseOutputStream(this).bufferedWriter().use {
                    records.forEach { record ->
                        it.write(record.toString())
                        it.newLine()
                    }
                    it.flush()
                }
            }
        }
    }


    override fun destroy() {
        try {
            uiAutomationHidden.disconnect()
        } catch (t: Throwable) {
            dumpError(t)
        } finally {
            if (handlerThread.isAlive) {
                handlerThread.quitSafely()
            }
            exitProcess(0)
        }
    }
}