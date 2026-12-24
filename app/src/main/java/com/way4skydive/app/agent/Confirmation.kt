package com.way4skydive.app.agent

import com.way4skydive.app.llm.AgentAction

internal fun automaticApproval(guard: Boolean, action: AgentAction): String? =
    if (!guard && action.action == "ask_confirm") "已自动放行，请直接输出下一步具体点击/输入动作" else null
private val sensitive = Regex("支付|付款|转账|下单|购买|发送|发布|删除|清空|密码|授权|允许|确认|提交|pay|transfer|send|delete|password|purchase|submit|publish|allow", RegexOption.IGNORE_CASE)
private val center = Regex("""\((\d+),(\d+)\)$""")

internal fun sensitiveHit(action: AgentAction, nodes: String): String? {
    for (text in listOf(action.status, action.text)) sensitive.find(text)?.let { return it.value }
    val x = action.x ?: return null
    val y = action.y ?: return null
    for (line in nodes.lineSequence()) {
        val match = center.find(line) ?: continue
        val dx = (match.groupValues[1].toIntOrNull() ?: continue) - x
        val dy = (match.groupValues[2].toIntOrNull() ?: continue) - y
        if (dx * dx + dy * dy <= 55 * 55) sensitive.find(line)?.let { return it.value }
    }
    return null
}
