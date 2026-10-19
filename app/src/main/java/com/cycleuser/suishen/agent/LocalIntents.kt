package com.cycleuser.suishen.agent

/**
 * Common commands parsed on the phone, with the model kept out of it.
 *
 * Why this exists: measured on this phone, a 0.8B model asked "设一个明天早上7点的
 * 闹钟" logged the thought "I can use set_alarm" and then answered without calling
 * it; the same for "关闭声音". Prefill alone costs 30 s per turn, so a wrong answer
 * is expensive as well as useless.
 *
 * The division of labour is deliberate:
 *  * a closed set of shapes (alarm at HH:MM, timer of N minutes, volume N, brightness
 *    N, open a settings page) is parsed here deterministically and executed at once;
 *  * everything else - every request that needs judgement, the screen, or a chain of
 *    steps - still goes to the model, which is what it is good at.
 *
 * A wrong parse is recoverable: nothing here is irreversible, and the reply states
 * exactly what was done so the user can correct it.
 */
object LocalIntents {

    data class Action(
        val tool: String,
        val args: Map<String, Any?>,
        /** String resource for the one-line confirmation, resolved by the caller. */
        val replyRes: Int,
        val replyText: String = "",
        val replyNumber: Int = 0,
    )

    private val CN_DIGITS = mapOf(
        '零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
        '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9, '十' to 10,
    )

    /** "十" -> 10, "十五" -> 15, "二十三" -> 23, "3" -> 3. */
    private fun number(text: String): Int? {
        val t = text.trim()
        if (t.isEmpty()) return null
        t.toIntOrNull()?.let { return it }
        if (t == "半") return 0
        var total = 0
        var current = 0
        for (ch in t) {
            val digit = CN_DIGITS[ch] ?: return null
            if (ch == '十') {
                total += (if (current == 0) 1 else current) * 10
                current = 0
            } else {
                current = digit
            }
        }
        return total + current
    }

    fun parse(text: String): Action? {
        val raw = text.trim()
        if (raw.isEmpty()) return null
        val t = raw.lowercase().replace(" ", "")

        alarm(raw, t)?.let { return it }
        timer(raw, t)?.let { return it }
        volume(raw, t)?.let { return it }
        brightness(raw, t)?.let { return it }
        settings(raw, t)?.let { return it }
        return null
    }

    // ---- alarm ------------------------------------------------------------

    private val ALARM_HINT = Regex("闹钟|叫醒|alarm|wakeup")
    private val CLOCK_TIME = Regex("(\\d{1,2}|[零一二两三四五六七八九十]{1,3})\\s*[:：点時时]\\s*(\\d{1,2}|[零一二两三四五六七八九十]{1,3}|半)?\\s*分?")

    private fun alarm(raw: String, t: String): Action? {
        if (!ALARM_HINT.containsMatchIn(t)) return null
        val m = CLOCK_TIME.find(t) ?: return null
        var hour = number(m.groupValues[1]) ?: return null
        val minutePart = m.groupValues[2]
        val minute = when {
            minutePart.isEmpty() -> 0
            minutePart == "半" -> 30
            else -> number(minutePart) ?: 0
        }
        val afternoon = Regex("下午|晚上|傍晚|pm|evening|afternoon").containsMatchIn(t)
        val morning = Regex("早上|上午|凌晨|am|morning").containsMatchIn(t)
        if (afternoon && hour in 1..11) hour += 12
        if (morning && hour == 12) hour = 0
        if (hour !in 0..23 || minute !in 0..59) return null
        return Action(
            "set_alarm",
            mapOf("hour" to hour, "minute" to minute),
            com.cycleuser.suishen.R.string.say_alarm,
            replyText = "%02d:%02d".format(hour, minute),
        )
    }

    // ---- timer ------------------------------------------------------------

    private val TIMER_HINT = Regex("倒计时|计时器|计时|timer|countdown|提醒我|分钟后")
    private val DURATION = Regex(
        "(\\d+(?:\\.\\d+)?|[零一二两三四五六七八九十半]{1,3})\\s*(个)?\\s*(小时|钟头|分钟|分|秒|hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)"
    )

    private fun timer(raw: String, t: String): Action? {
        if (TIMER_HINT.containsMatchIn(t).not()) return null
        var seconds = 0.0
        var found = false
        for (m in DURATION.findAll(t)) {
            val valueText = m.groupValues[1]
            val value = if (valueText == "半") 0.5 else number(valueText)?.toDouble() ?: continue
            found = true
            seconds += when (m.groupValues[3].first()) {
                '小', '钟', 'h' -> value * 3600
                '分', 'm' -> value * 60
                else -> value
            }
        }
        if (!found || seconds <= 0) return null
        val total = seconds.toInt().coerceAtLeast(1)
        val human = when {
            total % 3600 == 0 -> "${total / 3600} 小时"
            total % 60 == 0 -> "${total / 60} 分钟"
            else -> "$total 秒"
        }
        return Action("set_timer", mapOf("seconds" to total), com.cycleuser.suishen.R.string.say_timer, replyText = human)
    }

    // ---- volume / brightness ---------------------------------------------

    private val PERCENT = Regex("(\\d{1,3})\\s*%|(\\d{1,3})\\s*(?:百分之)")

    private fun percentIn(t: String): Int? {
        PERCENT.find(t)?.let { m ->
            val value = m.groupValues[1].ifEmpty { m.groupValues[2] }.toIntOrNull()
            if (value != null) return value.coerceIn(0, 100)
        }
        // 一半 / 最大 / 最小
        if (Regex("一半|半数|half").containsMatchIn(t)) return 50
        if (Regex("最大|最响|loudest|max").containsMatchIn(t)) return 100
        if (Regex("最小|最轻|min").containsMatchIn(t)) return 5
        return null
    }

    private fun volume(raw: String, t: String): Action? {
        if (!Regex("音量|声音大小|volume").containsMatchIn(t)) return null
        val level = percentIn(t) ?: return null
        val stream = when {
            Regex("闹钟|alarm").containsMatchIn(t) -> "alarm"
            Regex("铃声|来电|ring").containsMatchIn(t) -> "ring"
            Regex("通知|notification").containsMatchIn(t) -> "notification"
            else -> "media"
        }
        return Action(
            "set_volume",
            mapOf("level" to level, "stream" to stream),
            com.cycleuser.suishen.R.string.say_volume,
            replyText = stream,
            replyNumber = level,
        )
    }

    private fun brightness(raw: String, t: String): Action? {
        if (!Regex("亮度|brightness").containsMatchIn(t)) return null
        val level = percentIn(t)?.coerceAtLeast(5) ?: return null
        return Action("set_brightness", mapOf("level" to level), com.cycleuser.suishen.R.string.say_brightness, replyNumber = level)
    }

    // ---- settings pages ---------------------------------------------------

    private val PANELS = listOf(
        "蓝牙" to "bluetooth", "bluetooth" to "bluetooth",
        "wifi" to "wifi", "无线" to "wifi", "wlan" to "wifi",
        "显示" to "display", "display" to "display",
        "电池" to "battery", "battery" to "battery",
        "声音" to "sound", "sound" to "sound",
        "勿扰" to "dnd", "免打扰" to "dnd",
        "定位" to "location", "location" to "location",
        "飞行模式" to "airplane", "airplane" to "airplane",
        "无障碍" to "accessibility", "accessibility" to "accessibility",
        "语言" to "language", "language" to "language",
        "存储" to "storage", "storage" to "storage",
        "流量" to "data", "data" to "data",
        "应用" to "apps", "apps" to "apps",
    )

    private fun settings(raw: String, t: String): Action? {
        if (!Regex("设置|settings").containsMatchIn(t)) return null
        if (!Regex("打开|进入|跳转|open|go").containsMatchIn(t)) return null
        val panel = PANELS.firstOrNull { (needle, _) -> t.contains(needle) }?.second ?: return null
        return Action("open_settings_panel", mapOf("panel" to panel), com.cycleuser.suishen.R.string.say_settings, replyText = panel)
    }
}
