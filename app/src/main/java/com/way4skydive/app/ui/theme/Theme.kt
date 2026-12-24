package com.way4skydive.app.ui.theme

import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val colors = darkColorScheme(
    background = Color(0xFF0A0E17), surface = Color(0xFF111827),
    surfaceContainer = Color(0xFF111827), surfaceVariant = Color(0xFF192437),
    primary = Color(0xFF22D3EE), onPrimary = Color(0xFF032630),
    secondary = Color(0xFF38BDF8), secondaryContainer = Color(0xFF123449),
    onSecondaryContainer = Color(0xFF71E7FC), onSurface = Color(0xFFF3F7FF),
    onSurfaceVariant = Color(0xFFA3B3C9), outline = Color(0xFF42536B)
)

@Composable
fun DiveTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = colors, content = content)
