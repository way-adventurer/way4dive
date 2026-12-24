package com.way4skydive.app.llm

import org.json.JSONObject
import org.json.JSONTokener

/** Directions always describe the finger, not the viewport. */
internal enum class SwipeDirection(val label: String, val x: Int, val y: Int, val x2: Int, val y2: Int) {
    SWIPE_UP("向上滑动", 500, 780, 500, 280),
    SWIPE_DOWN("向下滑动", 500, 280, 500, 780),
    SWIPE_LEFT("向左滑动", 820, 500, 180, 500),
    SWIPE_RIGHT("向右滑动", 180, 500, 820, 500);

    fun asAction(thought: String = "") =
        AgentAction("swipe", label, thought, x, y, x2, y2, "", "", "")

    companion object {
        fun fromCommand(command: String) = entries.firstOrNull { it.name.equals(command, true) }

        // Match the whole instruction so a multi-step task never ends at its first swipe.
        private val single = Regex("""(?:请)?(?:帮我)?(?:往|向)?([上下左右])滑(?:动)?(?:一下|一次|一回|下)?""")
        fun singleGoal(goal: String): SwipeDirection? {
            val text = goal.filterNot { it.isWhitespace() }.trimEnd('。', '！', '!', '.', '，', ',')
            return when (single.matchEntire(text)?.groupValues?.get(1)) {
                "上" -> SWIPE_UP
                "下" -> SWIPE_DOWN
                "左" -> SWIPE_LEFT
                "右" -> SWIPE_RIGHT
                else -> null
            }
        }
    }
}

data class AgentAction(
    val action: String, val status: String, val thought: String,
    val x: Int?, val y: Int?, val x2: Int?, val y2: Int?,
    val text: String, val reason: String, val summary: String
) {
    val location get() = if (x == null) "" else " ($x,$y)" + if (x2 == null) "" else " → ($x2,$y2)"

    companion object {
        fun parse(raw: String): AgentAction {
            val input = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            val reader = JSONTokener(input)
            val o = reader.nextValue() as JSONObject
            require(reader.nextClean().code == 0)
            fun string(k: String) = o.opt(k) as? String ?: ""
            SwipeDirection.fromCommand(string("action"))?.let {
                return it.asAction(string("thought").take(160))
            }
            fun coord(k: String): Int? {
                if (o.isNull(k)) return null
                val v = o.get(k)
                require(v is Int && v in 0..1000)
                return v
            }
            val a = AgentAction(string("action"), string("status").take(40), string("thought").take(160),
                coord("x"), coord("y"), coord("x2"), coord("y2"),
                cleanTypeText(string("text")), string("reason"), string("summary"))
            require(a.status.isNotBlank())
            when (a.action) {
                "tap", "longpress" -> require(a.x != null && a.y != null)
                "swipe" -> require(listOf(a.x, a.y, a.x2, a.y2).none { it == null })
                "type" -> require((a.x == null) == (a.y == null) && a.text.length in 1..4000)
                "ask_confirm" -> require(a.reason.isNotBlank() && a.reason.length <= 400)
                "done" -> require(a.summary.isNotBlank())
                "home", "back", "wait" -> Unit
                else -> error("未知动作")
            }
            return a
        }
    }
}


internal suspend fun AgentAction.dispatchLongPress(press: suspend (Int, Int, Long) -> Unit) {
    require(action == "longpress")
    press(requireNotNull(x), requireNotNull(y), 650L)
}
