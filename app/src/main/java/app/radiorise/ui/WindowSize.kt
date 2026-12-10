package app.radiorise.ui

import androidx.activity.compose.LocalActivity
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowHeightSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.runtime.Composable

/**
 * Ширина окна для адаптивных экранов (телефон-Compact vs планшет/ландшафт-Medium+).
 * Без activity (preview, звонок до attach) — Compact: телефонная вёрстка.
 */
@OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
@Composable
internal fun currentWindowWidthSizeClass(): WindowWidthSizeClass {
    val activity = LocalActivity.current ?: return WindowWidthSizeClass.Compact
    return calculateWindowSizeClass(activity).widthSizeClass
}

/**
 * Высота окна: отличает телефон в ландшафте (Compact) от планшета (Medium+).
 * Используется для компактного мини-плеера в машине. Fallback — Medium.
 */
@OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
@Composable
internal fun currentWindowHeightSizeClass(): WindowHeightSizeClass {
    val activity = LocalActivity.current ?: return WindowHeightSizeClass.Medium
    return calculateWindowSizeClass(activity).heightSizeClass
}
