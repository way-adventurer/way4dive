package com.way4skydive.app.service

import kotlinx.coroutines.delay

/** Only expected interaction failures may be sent back to the planner. */
internal class RecoverableActionException(message: String) : Exception(message)
internal class StaleFrameException : Exception()
internal class VisualPastePending(val text: String, val tapped: Boolean) : Exception()

internal interface AiInput {
    fun ready(): Boolean
    fun commitText(text: String): Boolean
}

// An IME can move the entire chat bar without changing the app's window ID.
internal class LayoutGeneration {
    private var previous: Pair<Int, Int?>? = null
    private var generation = 0

    fun observe(window: Int, keyboardTop: Int?): Int {
        val key = window to keyboardTop
        if (key != previous) {
            previous = key
            generation++
        }
        return generation
    }
}

internal fun requireCompletedGesture(completed: Boolean) {
    if (!completed) throw RecoverableActionException("手势被系统打断")
}

internal suspend fun <T : Any> awaitActiveRoot(
    pause: suspend (Long) -> Unit = { delay(it) },
    read: () -> T?
): T {
    repeat(3) {
        read()?.let { return it }
        pause(120)
    }
    return read() ?: throw RecoverableActionException("转场期间暂时无法读取窗口")
}

internal data class InputPoint(val x: Int, val y: Int) {
    fun distanceSquared(other: InputPoint): Int {
        val dx = x - other.x
        val dy = y - other.y
        return dx * dx + dy * dy
    }
}

internal interface InputField {
    val focused: Boolean
    val editable: Boolean
    val visible: Boolean
    val password: Boolean
    val center: InputPoint
    fun focus(): Boolean
    fun click(): Boolean
    fun setText(text: String): Boolean
    fun paste(text: String): Boolean
}

internal fun selectInputField(
    target: InputPoint?,
    focused: InputField?,
    candidates: () -> List<InputField>
): InputField? {
    check(focused?.password != true) { "密码框已阻止操作" }
    if (focused?.editable == true && focused.visible) return focused
    val visible = candidates().filter { it.visible && it.editable }
    val fields = visible.filterNot { it.password }
    check(fields.isNotEmpty() || visible.isEmpty()) { "密码框已阻止操作" }
    return if (target == null) fields.maxByOrNull { it.center.y }
    else fields.minByOrNull { it.center.distanceSquared(target) }
}

internal suspend fun enterText(
    text: String,
    target: InputPoint?,
    tap: suspend (Int, Int) -> Unit,
    lookup: (InputPoint?) -> InputField?,
    pause: suspend (Long) -> Unit = { delay(it) },
    ime: AiInput? = null,
    copyForVisualPaste: ((String) -> Unit)? = null
) {
    val direct = lookup(target)
    if (direct != null && direct.visible && direct.editable && !direct.password && direct.setText(text)) return

    // Keep an explicitly selected AI keyboard usable when the app exposes no editor.
    if (direct == null && ime?.ready() == true && ime.commitText(text)) return
    val tapped = target != null
    if (target != null) {
        tap(target.x, target.y)
        pause(500)
    }
    var field = if (tapped) lookup(target) else direct
    var polls = 0
    while (tapped && field == null && polls++ < 5) {
        if (ime?.ready() == true && ime.commitText(text)) return
        pause(100)
        field = lookup(target)
    }
    if (field == null) {
        if (tapped && ime?.ready() == true && ime.commitText(text)) return
        if (copyForVisualPaste != null) {
            copyForVisualPaste(text)
            throw VisualPastePending(text, tapped)
        }
        throw RecoverableActionException("当前界面未找到可编辑输入框")
    }
    var current = field
    check(!current.password) { "密码框已阻止操作" }
    if (tapped && current.setText(text)) return
    var clicked = false
    val needsFocus = !current.focused
    if (needsFocus) {
        if (!current.focus() && current.click()) clicked = true
        pause(120)
        // Focus and keyboard layout changes can replace the original accessibility node.
        current = lookup(target) ?: throw RecoverableActionException("聚焦后输入框已消失")
    }
    check(!current.password) { "密码框已阻止操作" }
    val writtenAfterFocus = needsFocus && current.setText(text)
    if (!writtenAfterFocus && !current.paste(text)) {
        throw RecoverableActionException("输入框未接受文本或粘贴")
    }
    if (clicked) pause(450)
}
