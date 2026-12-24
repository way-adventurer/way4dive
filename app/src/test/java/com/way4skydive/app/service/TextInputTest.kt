package com.way4skydive.app.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TextInputTest {
    private class Keyboard(var active: Boolean, val accepts: Boolean = true) : AiInput {
        val commits = mutableListOf<String>()
        override fun ready() = active
        override fun commitText(text: String): Boolean {
            commits.add(text)
            return accepts
        }
    }

    @Test fun activeKeyboardWinsAndPreservesUnicode() = runBlocking {
        val keyboard = Keyboard(true)
        val text = "你好，Way4Skydive! 👩‍💻"
        enterText(text, InputPoint(400, 900), { _, _ -> fail() }, { null },
            { fail() }, keyboard, copyForVisualPaste = { fail() })
        assertEquals(listOf(text), keyboard.commits)
    }

    @Test fun waitsUpTo500msAndOnlyTapsOnce() = runBlocking {
        val keyboard = Keyboard(false)
        var taps = 0
        var elapsed = 0L
        enterText("中文", InputPoint(100, 800), { _, _ -> taps++ }, { null },
            { elapsed += it; keyboard.active = elapsed >= 500 }, keyboard)
        assertEquals(500L, elapsed)
        assertEquals(1, taps)
        assertEquals(listOf("中文"), keyboard.commits)
    }

    @Test fun directWriteTakesPriorityEvenWithAnIme() = runBlocking {
        val keyboard = Keyboard(true, false)
        val field = Field()
        enterText("ok", null, { _, _ -> fail() }, { field }, {}, keyboard,
            copyForVisualPaste = { fail() })
        assertTrue(keyboard.commits.isEmpty())
        assertEquals(listOf("set:ok"), field.actions)
    }

    @Test fun timeoutDoesNotTapTwiceOrRetryOnKeyboard() = runBlocking {
        var taps = 0
        val pending = runCatching {
            enterText("ok", InputPoint(400, 939), { _, _ -> taps++ }, { null }, {}, Keyboard(false),
                copyForVisualPaste = {})
        }.exceptionOrNull()
        assertTrue(pending is VisualPastePending)
        assertEquals(1, taps)
        Unit
    }

    @Test fun noCoordinatesCanCopyWithoutTouchingAndPasswordsAreBlocked() = runBlocking {
        var copied = ""
        val error = runCatching {
            enterText("x", null, { _, _ -> fail() }, { null }, {}, copyForVisualPaste = { copied = it })
        }.exceptionOrNull()
        assertTrue(error is VisualPastePending && !error.tapped)
        assertEquals("x", copied)
        for (type in listOf(0x81, 0x91, 0xe1, 0x12)) assertTrue(passwordInput(type))
        assertFalse(passwordInput(0x224001))
    }

    @Test fun sameWindowKeyboardTransitionInvalidatesBothOldLayouts() {
        val layouts = LayoutGeneration()
        val closed = layouts.observe(1779, null)
        val open = layouts.observe(1779, 1748)
        assertNotEquals(closed, open)
        assertEquals(open, layouts.observe(1779, 1748))
        assertNotEquals(open, layouts.observe(1779, 1600))
        val hiddenAgain = layouts.observe(1779, null)
        assertNotEquals(closed, hiddenAgain)
        assertNotEquals(hiddenAgain, layouts.observe(1780, null))
    }
    private class Field(
        override val center: InputPoint = InputPoint(500, 500),
        override val focused: Boolean = false,
        override val visible: Boolean = true,
        override val editable: Boolean = true,
        override val password: Boolean = false,
        val acceptsFocus: Boolean = true,
        val acceptsText: Boolean = true
    ) : InputField {
        val actions = mutableListOf<String>()
        override fun focus(): Boolean { actions.add("focus"); return acceptsFocus }
        override fun click() = actions.add("click")
        override fun setText(text: String): Boolean { actions.add("set:$text"); return acceptsText }
        override fun paste(text: String) = actions.add("paste:$text")
    }

    @Test fun fakeSearchBarRevealsEditorAfterTransitionWithoutClipboard() = runBlocking {
        val search = Field()
        var elapsed = 0L
        var taps = 0
        enterText("搜索词", InputPoint(400, 90), { _, _ -> taps++ },
            { if (elapsed >= 700) search else null }, { elapsed += it },
            copyForVisualPaste = { fail("unexpected copy") })
        assertEquals(700L, elapsed)
        assertEquals(1, taps)
        assertEquals(listOf("set:搜索词"), search.actions)
    }

    @Test fun tapCanOpenAnotherWindowAndFocusOnSixthPoll() = runBlocking {
        var window = 1
        val original = Field(focused = true, acceptsText = false)
        val search = Field(focused = true)
        var elapsed = 0L
        enterText("微信", InputPoint(240, 120), { x, y ->
            assertEquals(240, x)
            assertEquals(120, y)
            window = 2
        }, { point ->
            when {
                window == 1 -> original
                elapsed < 600 -> null
                else -> selectInputField(point, search) { error("focused field should skip DFS") }
            }
        }, { elapsed += it })
        assertEquals(600L, elapsed)
        assertEquals(listOf("set:微信"), original.actions)
        assertEquals(listOf("set:微信"), search.actions)
    }

    @Test fun nearestVisibleEditableWinsAndReplacedNodeReceivesPaste() = runBlocking {
        val target = InputPoint(100, 200)
        val near = Field(InputPoint(105, 199), acceptsFocus = false, acceptsText = false)
        val far = Field(InputPoint(350, 200))
        val keyboard = Field(focused = true, acceptsText = false)
        val nodes = listOf(far, Field(target, editable = false), Field(target, visible = false),
            Field(target, password = true), near)
        val waits = mutableListOf<Long>()
        enterText("hello", target, { _, _ -> }, { point ->
            val focused = if (waits.lastOrNull() == 120L) keyboard else Field(editable = false)
            selectInputField(point, focused) { nodes }
        }, { waits.add(it) })
        assertEquals(listOf(500L, 120L, 450L), waits)
        assertEquals(listOf("set:hello", "set:hello", "focus", "click"), near.actions)
        assertTrue(far.actions.isEmpty())
        assertEquals(listOf("set:hello", "paste:hello"), keyboard.actions)
    }

    @Test fun withoutCoordinatesChooseBottomOrOnlyField() = runBlocking {
        val top = Field(InputPoint(800, 120))
        val bottom = Field(InputPoint(400, 890))
        assertSame(top, selectInputField(null, null) { listOf(top) })
        enterText("消息", null, { _, _ -> fail("unexpected tap") }, {
            selectInputField(null, null) { listOf(bottom, top) }
        }, {})
        assertEquals(listOf("set:消息"), bottom.actions)
        assertTrue(top.actions.isEmpty())
    }

    @Test fun directWriteSkipsTapFocusAndKeyboardDelay() = runBlocking {
        val field = Field()
        enterText("hello", InputPoint(500, 500), { _, _ -> fail("tap") },
            { selectInputField(it, Field(focused = true, visible = false)) { listOf(field) } },
            { fail("delay") })
        assertEquals(listOf("set:hello"), field.actions)
    }

    @Test fun noEditorIsRecoverableButPasswordNeverIs() = runBlocking {
        val missing = runCatching { enterText("test", null, { _, _ -> }, { null }, {}) }.exceptionOrNull()
        assertTrue(missing is RecoverableActionException)
        val password = Field(focused = true, password = true)
        val error = runCatching {
            enterText("test", null, { _, _ -> }, { selectInputField(it, password) { listOf(Field()) } }, {})
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertTrue(password.actions.isEmpty())
        assertThrows(IllegalStateException::class.java) { selectInputField(null, null) { listOf(password) } }
        Unit
    }

    @Test fun transitionRetriesThreeTimesWithoutCatchingSecurityErrors() = runBlocking {
        val delays = mutableListOf<Long>()
        val node = awaitActiveRoot({ delays.add(it) }) { if (delays.size < 3) null else "new" }
        assertEquals("new", node)
        assertEquals(listOf(120L, 120L, 120L), delays)
        val missing = runCatching { awaitActiveRoot<String>({}) { null } }.exceptionOrNull()
        assertTrue(missing is RecoverableActionException)
        val locked = runCatching { awaitActiveRoot<String>({ fail() }) { error("locked") } }.exceptionOrNull()
        assertEquals("locked", locked?.message)
    }
}
