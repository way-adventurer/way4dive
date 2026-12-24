package com.way4skydive.app.service

import android.content.ComponentName
import android.content.Context
import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.way4skydive.app.R
import kotlin.math.roundToInt

internal fun Context.usesAiKeyboard(): Boolean {
    val id = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) ?: return false
    return ComponentName.unflattenFromString(id) == ComponentName(this, Way4SkydiveInputMethodService::class.java)
}

internal fun passwordInput(type: Int): Boolean {
    val variation = type and InputType.TYPE_MASK_VARIATION
    return when (type and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        else -> false
    }
}

class Way4SkydiveInputMethodService : InputMethodService() {
    private var started = false

    override fun onCreate() {
        super.onCreate()
        AccessibilityBridge.ime = this
        AccessibilityBridge.inputActive.value = false
    }

    override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        started = true
        AccessibilityBridge.ime = this
        AccessibilityBridge.inputActive.value = hasActiveConnection()
    }

    private fun reset() {
        started = false
        if (AccessibilityBridge.ime === this) AccessibilityBridge.inputActive.value = false
    }

    override fun onFinishInput() {
        reset()
        super.onFinishInput()
    }

    override fun onUnbindInput() {
        reset()
        super.onUnbindInput()
    }

    override fun onDestroy() {
        reset()
        if (AccessibilityBridge.ime === this) AccessibilityBridge.ime = null
        super.onDestroy()
    }

    fun hasActiveConnection() = started && currentInputConnection != null &&
        currentInputEditorInfo?.inputType?.let { it != InputType.TYPE_NULL } == true

    fun commitText(text: String): Boolean {
        if (!hasActiveConnection() || !usesAiKeyboard()) return false
        val editor = currentInputEditorInfo ?: return false
        check(!passwordInput(editor.inputType)) { "密码框已阻止操作" }
        return currentInputConnection?.commitText(text, 1) == true
    }

    override fun onEvaluateFullscreenMode() = false

    override fun onCreateInputView(): View {
        fun dp(n: Int) = (resources.displayMetrics.density * n).roundToInt()
        return LinearLayout(this).apply {
            setBackgroundColor(Color.rgb(19, 28, 36))
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(6), 0)
            addView(TextView(context).apply {
                setText(R.string.ime_ready)
                setTextColor(Color.WHITE)
                textSize = 14f
                gravity = Gravity.CENTER_VERTICAL
                isSingleLine = true
            }, LinearLayout.LayoutParams(0, dp(36), 1f))
            addView(Button(context, null, android.R.attr.borderlessButtonStyle).apply {
                setText(R.string.ime_switch)
                setTextColor(Color.rgb(92, 229, 224))
                setPadding(dp(10), 0, dp(10), 0)
                textSize = 14f
                setOnClickListener { context.getSystemService(InputMethodManager::class.java)?.showInputMethodPicker() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)))
        }
    }
}
