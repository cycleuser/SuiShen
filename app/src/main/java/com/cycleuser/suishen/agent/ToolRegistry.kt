package com.cycleuser.suishen.agent

import com.cycleuser.suishen.agent.tools.AppTools
import com.cycleuser.suishen.agent.tools.CommTools
import com.cycleuser.suishen.agent.tools.LibraryTools
import com.cycleuser.suishen.agent.tools.MemoryTools
import com.cycleuser.suishen.agent.tools.NotifyTools
import com.cycleuser.suishen.agent.tools.ScreenTools
import com.cycleuser.suishen.agent.tools.SystemTools
import com.cycleuser.suishen.util.Prefs

/**
 * Holds the tool catalogue and resolves the names the model actually writes.
 *
 * Small models abbreviate, re-case and invent synonyms ("read_screen" for
 * ui_dump, "click" for tap). Failing those calls teaches the model nothing and
 * burns a step each time, so names are matched loosely and the common synonyms
 * are aliased.
 */
class ToolRegistry(prefs: Prefs) {

    val tools: List<ToolSpec> = buildList {
        addAll(ScreenTools.all())
        addAll(AppTools.all())
        addAll(SystemTools.all())
        if (prefs.allowCommTools) addAll(CommTools.all())
        addAll(NotifyTools.all())
        addAll(MemoryTools.all())
        addAll(LibraryTools.all())
    }

    private val byNormalisedName: Map<String, ToolSpec> =
        tools.associateBy { normalise(it.name) }

    fun find(name: String): ToolSpec? {
        val direct = byNormalisedName[normalise(name)]
        if (direct != null) return direct
        val alias = ALIASES[normalise(name)] ?: return null
        return byNormalisedName[normalise(alias)]
    }

    /** The tool list as the model sees it, grouped by category. */
    fun promptSection(): String = promptSection(tools)

    fun promptSection(specs: List<ToolSpec>): String = buildString {
        specs.groupBy { it.category }.forEach { (category, group) ->
            append(category.heading).append(":\n")
            group.forEach { append(it.renderForPrompt()).append('\n') }
        }
    }

    /**
     * The few tools that could plausibly matter for this request.
     *
     * The full list is ~1200 tokens, and on this phone prefill runs at 44 tokens/s,
     * so every agent turn spent 30 seconds reading the catalogue before it could
     * start. Matching the request against a keyword table brings that to a few
     * hundred tokens. Returns null when nothing matches, which means "send
     * everything": a wrong shortlist is worse than a slow one.
     */
    fun shortlistFor(text: String, limit: Int = 10): List<ToolSpec>? {
        val t = text.lowercase()
        val scored = tools.mapNotNull { spec ->
            val hits = KEYWORDS[spec.name].orEmpty().count { t.contains(it) }
            if (hits == 0) null else spec to hits
        }
        if (scored.isEmpty()) return null
        // Keep the best few, but never silently drop a tool that scored the same as
        // the last one kept: ties are cheap and a missing tool is not.
        val sorted = scored.sortedByDescending { it.second }
        val cutoff = sorted.getOrNull(limit - 1)?.second ?: 1
        return sorted.filter { it.second >= cutoff }.map { it.first }
    }

    private fun normalise(name: String): String =
        name.lowercase().filter { it.isLetterOrDigit() }


        /**
         * Words a request uses when it needs a tool. Chinese and English, because
         * the user writes both and the tool names are English either way.
         */
        private val KEYWORDS: Map<String, List<String>> = mapOf(
            "launch_app" to listOf("打开", "启动", "运行", "launch", "open app", "start app"),
            "app_list" to listOf("应用列表", "有哪些应用", "installed app", "list app"),
            "current_app" to listOf("当前应用", "现在在哪个", "foreground"),
            "screen_size" to listOf("分辨率", "屏幕大小", "resolution"),
            "open_url" to listOf("网页", "网址", "链接", "url", "website", "浏览器"),
            "search_web" to listOf("搜索", "查一下", "搜一下", "search", "google", "百度"),
            "screenshot" to listOf("截图", "screenshot"),
            "open_settings_panel" to listOf("设置", "settings", "蓝牙", "wifi", "显示设置", "电池设置"),
            "open_intent" to listOf("intent", "action"),
            "call" to listOf("打电话", "拨号", "call "),
            "send_sms" to listOf("短信", "发消息", "sms", "text message"),
            "share_text" to listOf("分享", "share"),
            "contacts_search" to listOf("联系人", "通讯录", "contact"),
            "remember" to listOf("记住", "记一下", "remember", "note that"),
            "recall" to listOf("记得", "回忆", "recall", "what did i"),
            "forget" to listOf("忘掉", "忘记", "forget"),
            "notifications_list" to listOf("通知", "notification"),
            "notifications_dismiss_all" to listOf("清除通知", "dismiss notification"),
            "ui_dump" to listOf("屏幕", "界面", "看看", "读一下", "screen", "ui", "dump"),
            "tap" to listOf("点击", "点一下", "按一下", "tap", "click"),
            "long_press" to listOf("长按", "long press"),
            "swipe" to listOf("滑动", "划一下", "滚动", "swipe", "scroll"),
            "type_text" to listOf("输入", "打字", "填写", "type", "write"),
            "press" to listOf("返回键", "主页键", "按键", "back", "home", "enter"),
            "wait" to listOf("等一下", "等待", "wait"),
            "silence" to listOf("静音", "关闭声音", "别响", "mute", "silence"),
            "unsilence" to listOf("打开声音", "取消静音", "unmute"),
            "device_info" to listOf("电量", "电池", "设备", "battery", "device"),
            "set_volume" to listOf("音量", "volume"),
            "volume" to listOf("音量", "volume"),
            "set_brightness" to listOf("亮度", "brightness"),
            "set_ringer" to listOf("铃声", "响铃", "ringer"),
            "set_torch" to listOf("手电筒", "闪光灯", "torch", "flashlight"),
            "set_alarm" to listOf("闹钟", "叫醒", "alarm"),
            "set_timer" to listOf("倒计时", "计时", "timer", "countdown"),
            "clipboard_get" to listOf("剪贴板", "clipboard"),
            "clipboard_set" to listOf("复制", "copy"),
            "location" to listOf("位置", "定位", "location", "gps"),
            "time_now" to listOf("几点", "时间", "日期", "time", "date"),
            "library_search" to listOf("书", "作品", "小说", "诗", "文学", "名著", "诺贝尔", "诺奖",
                "作者", "读", "book", "novel", "poem", "literature", "author", "read "),
            "library_read" to listOf("读", "看看", "原文", "开头", "章节", "read ", "excerpt", "passage"),
            "library_find" to listOf("原文", "引用", "哪一句", "句子", "quote", "line", "phrase"),
        )

    companion object {
        /** name the model wrote -> name we have */
        private val ALIASES = mapOf(
            "screen" to "ui_dump",
            "readscreen" to "ui_dump",
            "screendump" to "ui_dump",
            "dumpui" to "ui_dump",
            "dump" to "ui_dump",
            "getscreen" to "ui_dump",
            "screenshottext" to "ui_dump",
            "click" to "tap",
            "clickelement" to "tap",
            "tapnode" to "tap",
            "tapelement" to "tap",
            "pressnode" to "tap",
            "input" to "type_text",
            "inputtext" to "type_text",
            "typ" to "type_text",
            "settext" to "type_text",
            "write" to "type_text",
            "entertext" to "type_text",
            "scroll" to "swipe",
            "scrolldown" to "swipe",
            "scrollup" to "swipe",
            "fling" to "swipe",
            "key" to "press",
            "presskey" to "press",
            "back" to "press",
            "home" to "press",
            "openapp" to "launch_app",
            "startapp" to "launch_app",
            "launch" to "launch_app",
            "appsearch" to "app_list",
            "listapps" to "app_list",
            "apps" to "app_list",
            "foregroundapp" to "current_app",
            "currentscreen" to "current_app",
            "battery" to "device_info",
            "status" to "device_info",
            "sysinfo" to "device_info",
            "phoneinfo" to "device_info",
            "volumeup" to "volume",
            "volumedown" to "volume",
            "mute" to "volume",
            "brightness" to "set_brightness",
            "flashlight" to "set_torch",
            "torch" to "set_torch",
            "settings" to "open_settings_panel",
            "opensettings" to "open_settings_panel",
            "urlopen" to "open_url",
            "browse" to "open_url",
            "search" to "search_web",
            "googlesearch" to "search_web",
            "sms" to "send_sms",
            "sendmessage" to "send_sms",
            "textmessage" to "send_sms",
            "dial" to "call",
            "phonecall" to "call",
            "findcontact" to "contacts_search",
            "lookupcontact" to "contacts_search",
            "notifications" to "notifications_list",
            "readnotifications" to "notifications_list",
            "clear_notifications" to "notifications_dismiss_all",
            "dismissnotifications" to "notifications_dismiss_all",
            "save" to "remember",
            "store" to "remember",
            "getmemory" to "recall",
            "lookup" to "recall",
            "delt" to "forget",
            "sleep" to "wait",
            "clock" to "time_now",
            "gettime" to "time_now",
            "gps" to "location",
            "whereami" to "location",
            "copy" to "clipboard_set",
            "paste" to "clipboard_get",
            "timer" to "set_timer",
            "alarm" to "set_alarm",
        )
    }
}
