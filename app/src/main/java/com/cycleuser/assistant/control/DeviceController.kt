package com.cycleuser.assistant.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import com.cycleuser.assistant.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** One entry of the accessibility tree as the model gets to see it. */
data class UiNode(
    val index: Int,
    val className: String,
    val text: String,
    val description: String,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val bounds: Rect,
    val viewId: String,
) {
    val centerX: Int get() = bounds.centerX()
    val centerY: Int get() = bounds.centerY()

    /** Short single-line rendering used both in the prompt and in the log. */
    fun render(): String {
        val label = when {
            text.isNotBlank() -> text
            description.isNotBlank() -> description
            else -> ""
        }.replace('\n', ' ').trim().take(56)

        val flags = buildString {
            if (clickable) append("click,")
            if (editable) append("edit,")
            if (scrollable) append("scroll,")
            if (checkable) append(if (checked) "checked," else "unchecked,")
            if (isNotEmpty()) deleteCharAt(length - 1)
        }
        val short = className.substringAfterLast('.')
        return buildString {
            append("[")
            append(index)
            append("] ")
            append(short)
            if (label.isNotEmpty()) {
                append(" \"")
                append(label)
                append("\"")
            }
            append(" @")
            append(centerX)
            append(",")
            append(centerY)
            if (flags.isNotEmpty()) {
                append(" (")
                append(flags)
                append(")")
            }
        }
    }
}

/**
 * Every phone action the agent can perform, in one place.
 *
 * All of it is routed through the accessibility service so it keeps working
 * across apps and OEM skins without root, ADB or a custom ROM.
 */
object DeviceController {

    private const val TAG = "device"

    @Volatile
    var foregroundPackage: String = ""
        private set

    @Volatile
    var foregroundActivity: String = ""
        private set

    /** Bumped whenever the visible content changes, so stale taps get caught. */
    @Volatile
    var screenGeneration: Long = 0L
        private set

    @Volatile
    private var lastDumpGeneration: Long = -1L

    private var cachedNodes: List<UiNode> = emptyList()
    private var cachedRaw: List<AccessibilityNodeInfo> = emptyList()

    private var screenWidth: Int = 1080
    private var screenHeight: Int = 2400

    val available: Boolean
        get() = CycleUserAccessibilityService.instance != null

    private val service: AccessibilityService?
        get() = CycleUserAccessibilityService.instance

    fun onScreenChanged() {
        screenGeneration++
    }

    /** Called by the accessibility service whenever the window in front changes. */
    fun updateForeground(packageName: String?, activityName: String?) {
        if (!packageName.isNullOrEmpty()) foregroundPackage = packageName
        if (!activityName.isNullOrEmpty()) foregroundActivity = activityName
    }

    fun updateScreenMetrics(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            screenWidth = width
            screenHeight = height
        }
    }

    fun screenSize(): Pair<Int, Int> = screenWidth to screenHeight

    private fun refreshForeground() {
        val root = service?.rootInActiveWindow ?: return
        val pkg = root.packageName?.toString()
        if (!pkg.isNullOrEmpty() && pkg != foregroundPackage) {
            foregroundPackage = pkg
            foregroundActivity = ""
        }
        if (foregroundPackage.isEmpty() && !pkg.isNullOrEmpty()) {
            foregroundPackage = pkg
        }
    }

    // -----------------------------------------------------------------------
    // Reading the screen
    // -----------------------------------------------------------------------

    /**
     * Walks the accessibility tree and returns the nodes worth showing a model.
     *
     * Clicks are addressed by index, and indices are stable only until the next
     * dump, which is why [clickNode] refuses to act on a stale list.
     */
    suspend fun dump(maxNodes: Int = 60): String = withContext(Dispatchers.Main) {
        val svc = service ?: return@withContext "error: accessibility service is not enabled"
        val root = svc.rootInActiveWindow
            ?: return@withContext "error: no active window (is the screen locked?)"

        refreshForeground()
        val out = ArrayList<UiNode>(maxNodes)
        val rawOut = ArrayList<AccessibilityNodeInfo>(maxNodes)
        val seen = HashSet<String>()

        visit(root, out, rawOut, seen, maxNodes)
        cachedNodes = out
        cachedRaw = rawOut
        lastDumpGeneration = screenGeneration

        if (out.isEmpty()) {
            return@withContext "screen: $foregroundPackage (no readable nodes; try screenshot)"
        }

        buildString {
            append("screen: ")
            append(foregroundPackage.ifEmpty { "?" })
            if (foregroundActivity.isNotEmpty()) {
                append(" / ")
                append(foregroundActivity.substringAfterLast('.'))
            }
            append(" (")
            append(screenWidth)
            append("x")
            append(screenHeight)
            append(")\n")
            out.forEach { append(it.render()).append('\n') }
            if (out.size >= maxNodes) {
                append("(list truncated at ").append(maxNodes).append(" nodes)")
            }
        }.trimEnd()
    }

    private fun visit(
        node: AccessibilityNodeInfo?,
        out: MutableList<UiNode>,
        rawOut: MutableList<AccessibilityNodeInfo>,
        seen: MutableSet<String>,
        maxNodes: Int,
    ) {
        if (node == null || out.size >= maxNodes) return
        if (!node.isVisibleToUser) return

        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        val clickable = node.isClickable
        val editable = node.isEditable
        val scrollable = node.isScrollable
        val checkable = node.isCheckable

        val interesting = text.isNotBlank() || desc.isNotBlank() || clickable || editable ||
            scrollable || checkable

        if (interesting) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val key = "$text|$desc|${rect.flattenToString()}"
            if (rect.width() > 0 && rect.height() > 0 && seen.add(key)) {
                val index = out.size
                out.add(
                    UiNode(
                        index = index,
                        className = node.className?.toString().orEmpty(),
                        text = text,
                        description = desc,
                        clickable = clickable,
                        editable = editable,
                        scrollable = scrollable,
                        checkable = checkable,
                        checked = node.isChecked,
                        bounds = rect,
                        viewId = node.viewIdResourceName.orEmpty(),
                    )
                )
                rawOut.add(node)
            }
        }

        val children = node.childCount
        for (i in 0 until children) {
            if (out.size >= maxNodes) break
            visit(node.getChild(i), out, rawOut, seen, maxNodes)
        }
    }

    fun lastDump(): List<UiNode> = cachedNodes

    private fun requireFreshNodes(action: String): List<UiNode>? {
        if (!available) return null
        if (cachedNodes.isEmpty()) {
            AppLog.w(TAG, "$action: no screen dump yet")
            return null
        }
        if (lastDumpGeneration != screenGeneration) {
            AppLog.w(TAG, "$action: screen changed since the last dump")
            return null
        }
        return cachedNodes
    }

    private fun rawFor(index: Int): AccessibilityNodeInfo? {
        val list = requireFreshNodes("node $index") ?: return null
        if (index < 0 || index >= list.size) return null
        return cachedRaw.getOrNull(index)
    }

    // -----------------------------------------------------------------------
    // Acting on the screen
    // -----------------------------------------------------------------------

    suspend fun clickNode(index: Int): String = withContext(Dispatchers.Main) {
        val node = rawFor(index)
        if (node == null) {
            return@withContext "error: unknown or stale node index $index. Call ui_dump again."
        }
        val target = findClickable(node) ?: node
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (ok) {
            cachedNodes = emptyList()
            "ok: clicked " + (target.text?.toString() ?: target.contentDescription?.toString() ?: "node $index")
        } else {
            val rect = Rect().also { target.getBoundsInScreen(it) }
            tapSync(rect.centerX().toFloat(), rect.centerY().toFloat())
        }
    }

    private fun findClickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 4) {
            if (current.isClickable) return current
            current = current.parent
            depth++
        }
        return null
    }

    suspend fun tapXY(x: Int, y: Int): String = withContext(Dispatchers.Main) {
        tapSync(x.toFloat(), y.toFloat())
    }

    private suspend fun tapSync(x: Float, y: Float): String {
        val svc = service ?: return "error: accessibility service is not enabled"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return "error: gestures need Android 7+"

        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        val done = withTimeoutOrNull(4000L) {
            suspendCancellableCoroutine<Boolean> { cont ->
                val callback = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }
                if (!svc.dispatchGesture(gesture, callback, null)) {
                    if (cont.isActive) cont.resume(false)
                }
            }
        }
        cachedNodes = emptyList()
        return if (done == true) "ok: tapped ${x.toInt()},${y.toInt()}" else "error: tap was rejected"
    }

    suspend fun longPress(index: Int): String = withContext(Dispatchers.Main) {
        val rect = rawFor(index)?.let { Rect().also { r -> it.getBoundsInScreen(r) } }
            ?: return@withContext "error: unknown or stale node index $index. Call ui_dump again."
        // ACTION_LONG_CLICK where the app implements it, otherwise a held gesture.
        val node = rawFor(index)
        if (node != null && node.isLongClickable &&
            node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
        ) {
            cachedNodes = emptyList()
            return@withContext "ok: long-pressed node $index"
        }
        val svc = service ?: return@withContext "error: accessibility service is not enabled"
        val path = Path().apply { moveTo(rect.centerX().toFloat(), rect.centerY().toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 700L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val done = withTimeoutOrNull(5000L) {
            suspendCancellableCoroutine<Boolean> { cont ->
                val callback = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(g: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }
                if (!svc.dispatchGesture(gesture, callback, null)) {
                    if (cont.isActive) cont.resume(false)
                }
            }
        }
        cachedNodes = emptyList()
        return@withContext if (done == true) "ok: long-pressed $index" else "error: long press rejected"
    }

    suspend fun setText(index: Int, text: String): String = withContext(Dispatchers.Main) {
        val node = rawFor(index)
            ?: return@withContext "error: unknown or stale node index $index. Call ui_dump again."
        if (!node.isEditable && node.className?.toString()?.contains("EditText") != true) {
            return@withContext "error: node $index is not a text field"
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        cachedNodes = emptyList()
        if (ok) "ok: typed into node $index" else "error: the app refused ACTION_SET_TEXT"
    }

    suspend fun swipe(direction: String, fraction: Float = 0.6f): String =
        withContext(Dispatchers.Main) {
            val svc = service ?: return@withContext "error: accessibility service is not enabled"
            val w = screenWidth
            val h = screenHeight
            val f = fraction.coerceIn(0.1f, 0.95f)
            val cx = w / 2f
            val cy = h / 2f
            val (x1, y1, x2, y2) = when (direction.lowercase()) {
                "up" -> listOf(cx, cy + h * f / 2, cx, cy - h * f / 2)
                "down" -> listOf(cx, cy - h * f / 2, cx, cy + h * f / 2)
                "left" -> listOf(cx + w * f / 2, cy, cx - w * f / 2, cy)
                "right" -> listOf(cx - w * f / 2, cy, cx + w * f / 2, cy)
                else -> return@withContext "error: direction must be up, down, left or right"
            }
            val path = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 260L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val done = withTimeoutOrNull(5000L) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    val callback = object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(g: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(g: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    }
                    if (!svc.dispatchGesture(gesture, callback, null)) {
                        if (cont.isActive) cont.resume(false)
                    }
                }
            }
            cachedNodes = emptyList()
            if (done == true) "ok: swiped $direction" else "error: swipe was rejected"
        }

    suspend fun press(key: String): String = withContext(Dispatchers.Main) {
        val svc = service ?: return@withContext "error: accessibility service is not enabled"
        val action = when (key.lowercase()) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents", "recent" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications", "notification" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quicksettings", "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            "lock" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            } else {
                return@withContext "error: lock screen needs Android 9+"
            }
            "powerscreen" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
            } else {
                return@withContext "error: power dialog needs Android 9+"
            }
            "screenshot" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT
            } else {
                return@withContext "error: screenshot key needs Android 9+"
            }
            else -> return@withContext "error: unknown key '$key' (back|home|recents|notifications|quicksettings|lock)"
        }
        val ok = svc.performGlobalAction(action)
        cachedNodes = emptyList()
        if (ok) "ok: pressed $key" else "error: the system refused $key"
    }

    suspend fun launch(packageName: String): String = withContext(Dispatchers.Main) {
        val ctx = CycleUserAccessibilityService.instance ?: return@withContext "error: service off"
        val intent = ctx.packageManager.getLaunchIntentForPackage(packageName)
            ?: return@withContext "error: no launcher activity for $packageName"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return@withContext try {
            ctx.startActivity(intent)
            cachedNodes = emptyList()
            foregroundPackage = packageName
            "ok: launched $packageName"
        } catch (t: Throwable) {
            "error: could not launch $packageName (${t.javaClass.simpleName})"
        }
    }

    suspend fun openIntent(intent: Intent): String = withContext(Dispatchers.Main) {
        val ctx = CycleUserAccessibilityService.instance ?: return@withContext "error: service off"
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(intent)
            "ok: opened ${intent.action}"
        } catch (t: Throwable) {
            "error: no app handles that request (${t.javaClass.simpleName})"
        }
    }

    suspend fun screenshot(context: Context): Bitmap? = withContext(Dispatchers.Main) {
        val svc = service ?: return@withContext null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@withContext null
        withTimeoutOrNull(6000L) {
            suspendCancellableCoroutine<Bitmap?> { cont ->
                svc.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    context.mainExecutor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            val bitmap = Bitmap.wrapHardwareBuffer(
                                result.hardwareBuffer,
                                result.colorSpace,
                            )
                            result.hardwareBuffer.close()
                            val copy = bitmap?.copy(Bitmap.Config.ARGB_8888, false)
                            bitmap?.recycle()
                            if (cont.isActive) cont.resume(copy)
                        }

                        override fun onFailure(errorCode: Int) {
                            AppLog.w(TAG, "screenshot failed: $errorCode")
                            if (cont.isActive) cont.resume(null)
                        }
                    },
                )
            }
        }
    }

    /** Turns a friendly app name into a package, using launcher labels. */
    fun resolveApp(name: String): Pair<String, String>? {
        val ctx = CycleUserAccessibilityService.instance ?: AppContextHolder.context ?: return null
        val needle = name.trim().lowercase()
        if (needle.isEmpty()) return null

        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val apps = pm.queryIntentActivities(intent, 0)
        val candidates = apps.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
            Triple(pkg, label, info.activityInfo?.name ?: "")
        }.distinctBy { it.first }

        candidates.firstOrNull { it.first.equals(needle, true) }?.let { return it.first to it.second }
        candidates.firstOrNull { it.second.equals(needle, true) }?.let { return it.first to it.second }
        candidates.firstOrNull { it.second.lowercase().startsWith(needle) }?.let { return it.first to it.second }
        candidates.firstOrNull { it.first.lowercase().contains(needle) }?.let { return it.first to it.second }
        candidates.firstOrNull { it.second.lowercase().contains(needle) }?.let { return it.first to it.second }
        return null
    }

    fun launchableApps(limit: Int = 400): List<Triple<String, String, String>> {
        val ctx = AppContextHolder.context ?: return emptyList()
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val apps = pm.queryIntentActivities(intent, 0)
        return apps.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(pkg)
            Triple(pkg, label, pkg)
        }.distinctBy { it.first }.sortedBy { it.second }.take(limit)
    }

    fun componentName(): ComponentName? = CycleUserAccessibilityService.instance?.let {
        ComponentName(it, CycleUserAccessibilityService::class.java)
    }
}

/**
 * Holds the application context for the few controllers that need one outside
 * of an Activity (app resolution, downloads, TTS).
 */
object AppContextHolder {
    @Volatile
    var context: Context? = null
}
