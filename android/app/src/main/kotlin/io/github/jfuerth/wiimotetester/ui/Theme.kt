package io.github.jfuerth.wiimotetester.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import io.github.jfuerth.wiimotetester.Tone

/** Verdict colours: fixed, so "good" is always green whatever the wallpaper. */
@Immutable
data class ToneColors(val container: Color, val content: Color)

@Immutable
data class StatusColors(
    val good: ToneColors,
    val bad: ToneColors,
    val warn: ToneColors,
    val info: ToneColors,
    /** Text/marks for "seen" (passed) items. */
    val pass: Color,
) {
    fun of(tone: Tone) = when (tone) {
        Tone.GOOD -> good
        Tone.BAD -> bad
        Tone.WARN -> warn
        Tone.INFO -> info
    }
}

private val LightStatus = StatusColors(
    good = ToneColors(Color(0xFFC8E6C9), Color(0xFF1B5E20)),
    bad = ToneColors(Color(0xFFFFCDD2), Color(0xFFB71C1C)),
    warn = ToneColors(Color(0xFFFFE0B2), Color(0xFF8A4B00)),
    info = ToneColors(Color(0xFFE3E7EE), Color(0xFF2B3442)),
    pass = Color(0xFF2E7D32),
)

private val DarkStatus = StatusColors(
    good = ToneColors(Color(0xFF1E4620), Color(0xFFB9F6CA)),
    bad = ToneColors(Color(0xFF5C1A1A), Color(0xFFFFCDD2)),
    warn = ToneColors(Color(0xFF4D3200), Color(0xFFFFE0B2)),
    info = ToneColors(Color(0xFF2B3442), Color(0xFFE3E7EE)),
    pass = Color(0xFF81C784),
)

val LocalStatusColors = staticCompositionLocalOf { LightStatus }

@Composable
fun TesterTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme) {
        androidx.compose.runtime.CompositionLocalProvider(
            LocalStatusColors provides if (dark) DarkStatus else LightStatus,
            content = content,
        )
    }
}
