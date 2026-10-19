package com.cycleuser.suishen.agent

/**
 * Commands so obvious that running them through a 0.8B model is a mistake.
 *
 * Measured on this phone: asked "关闭声音", the model reasoned "I need to use the
 * silence tool" and then answered with the user's own words instead of calling it.
 * Retrying helped sometimes and not others, and the user waited 35 seconds for
 * either outcome. A short, exact match on whole phrases removes that class of
 * failure: if the message *is* the command and nothing else, there is nothing to
 * interpret, and the tool runs immediately.
 *
 * Deliberately narrow:
 *  * the whole message has to match after trimming punctuation, so "关掉声音然后
 *    打开微信" still goes to the model, which is the only thing that can do the
 *    second half;
 *  * only reversible actions are here, so a bad match costs the user one tap;
 *  * anything that needs arguments (volume 30%, an alarm at 7) needs the model.
 */
object FastCommands {

    /** One phrase that maps straight onto a tool call. */
    data class Match(
        val tool: String,
        val args: Map<String, Any?>,
        /** String resource for the confirmation shown instead of a model answer. */
        val replyRes: Int,
        val replyText: String = "",
    )

    private fun m(tool: String, replyRes: Int, vararg args: Pair<String, Any?>): Match =
        Match(tool, args.toMap(), replyRes)

    private val table: Map<String, Match> = buildMap {
        // Mute
        listOf(
            "关闭声音", "关掉声音", "关声音", "静音", "声音关掉", "声音关了", "别响了", "不要响",
            "mute", "silence", "silent", "turn off the sound", "turn off sound", "mute the phone",
        ).forEach { put(it, m("silence", com.cycleuser.suishen.R.string.say_muted)) }
        // Unmute
        listOf(
            "打开声音", "开声音", "取消静音", "恢复声音", "声音打开", "取消静音模式",
            "unmute", "unsilence", "turn on the sound", "sound on",
        ).forEach { put(it, m("unsilence", com.cycleuser.suishen.R.string.say_unmuted)) }
        // Torch
        listOf("打开手电筒", "开手电筒", "开手电", "手电筒打开", "torch on", "flashlight on")
            .forEach { put(it, m("set_torch", com.cycleuser.suishen.R.string.say_torch_on, "on" to true)) }
        listOf("关闭手电筒", "关手电筒", "关手电", "手电筒关闭", "torch off", "flashlight off")
            .forEach { put(it, m("set_torch", com.cycleuser.suishen.R.string.say_torch_off, "on" to false)) }
    }

    /**
     * The tool call for [text], or null when the model should decide.
     *
     * Matching ignores case, surrounding whitespace and a trailing full stop or
     * question mark; it does not look inside longer sentences.
     */
    fun match(text: String): Match? {
        val normalised = text.trim()
            .trimEnd('。', '！', '!', '.', '，', ',', '；', ';')
            .lowercase()
            .replace(Regex("\\s+"), " ")
        return table[normalised]
    }
}
