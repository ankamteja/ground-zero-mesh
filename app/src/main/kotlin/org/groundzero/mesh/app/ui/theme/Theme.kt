package org.groundzero.mesh.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import org.groundzero.mesh.app.R

/**
 * The app's colour and type system, in one place.
 *
 * ### Who this is for
 *
 * Not a commuter browsing. Someone in the dark, on their side, possibly injured, possibly
 * wearing gloves, holding a phone at an angle they cannot change, with adrenaline destroying
 * their fine motor control. Every decision below follows from that and from nothing else.
 *
 * ### Atkinson Hyperlegible, bundled rather than downloaded
 *
 * Designed by the Braille Institute to be legible to low-vision readers by making characters
 * that are usually near-identical unmistakably different — `I` from `l` from `1`, `0` from
 * `O`. On this screen those are node IDs and danger scores.
 *
 * It is a bundled `.ttf`, not a Google Fonts downloadable font, and that is not a style
 * choice: downloadable fonts fetch through Play Services over the network. An app whose
 * entire premise is that the network is gone cannot have its typeface depend on one, and the
 * failure would be silent — a fallback face, on the one screen that has to be readable.
 *
 * ### The palette
 *
 * Red is reserved. Nothing in this app is red except the SOS control and a genuine alarm, so
 * that red always means the same thing. Blue carries everything a responder does. Both are
 * checked against their own foreground at 4.5:1 or better in both themes.
 *
 * And colour is never the only signal — every state that matters also carries a word. A phone
 * held by a colour-blind user at 3 a.m. through a cracked screen protector must not depend on
 * a hue to say whether the SOS was sent.
 */

private val AtkinsonHyperlegible = FontFamily(
    Font(R.font.atkinson_hyperlegible_regular, FontWeight.Normal),
    Font(R.font.atkinson_hyperlegible_bold, FontWeight.Bold),
)

/** Alert red. The SOS control and nothing else. */
private val AlertRed = Color(0xFFDC2626)
private val AlertRedBright = Color(0xFFEF4444)

/** Safety blue. Responder actions, links, the advisor. */
private val SafetyBlue = Color(0xFF2563EB)
private val SafetyBlueBright = Color(0xFF60A5FA)

private val Ink = Color(0xFF0F172A)
private val Paper = Color(0xFFFDF9F9)
private val Slate = Color(0xFF475569)

/**
 * Dark first in intent, even though light is the default scheme below.
 *
 * A phone in a collapsed building is the only light source in the room, and a white screen at
 * full brightness is both a battery cost and a thing that ruins the holder's night vision.
 * The dark scheme is therefore not a nicety; it is the one a casualty is most likely to see.
 */
private val DarkScheme = darkColorScheme(
    primary = SafetyBlueBright,
    onPrimary = Color(0xFF06142E),
    secondary = Color(0xFF94A3B8),
    onSecondary = Color(0xFF0B1220),
    error = AlertRedBright,
    onError = Color(0xFF1A0505),
    background = Color(0xFF0B1220),
    onBackground = Color(0xFFE8EDF5),
    surface = Color(0xFF131C2B),
    onSurface = Color(0xFFE8EDF5),
    surfaceVariant = Color(0xFF1E293B),
    // #94A3B8 on #1E293B is 6.4:1. The Material default here is far dimmer, and "muted"
    // text in this app is the reason line under a danger score.
    onSurfaceVariant = Color(0xFF94A3B8),
    outline = Color(0xFF475569),
)

private val LightScheme = lightColorScheme(
    primary = SafetyBlue,
    onPrimary = Color.White,
    secondary = Slate,
    onSecondary = Color.White,
    error = AlertRed,
    onError = Color.White,
    background = Paper,
    onBackground = Ink,
    surface = Color.White,
    onSurface = Ink,
    surfaceVariant = Color(0xFFF1F5F9),
    onSurfaceVariant = Slate,
    outline = Color(0xFFCBD5E1),
)

/**
 * Larger than Material's defaults across the board.
 *
 * Material 3's `bodyMedium` is 14sp. At arm's length, in the dark, with a shaking hand, 14sp
 * is not a size — it is a decoration. Body text starts at 17sp here and the display style
 * exists for exactly one string: the word on the SOS button.
 */
private val MeshTypography = Typography().let { base ->
    Typography(
        displayLarge = base.displayLarge.copy(fontFamily = AtkinsonHyperlegible, fontWeight = FontWeight.Bold, fontSize = 40.sp),
        headlineMedium = base.headlineMedium.copy(fontFamily = AtkinsonHyperlegible, fontWeight = FontWeight.Bold, fontSize = 26.sp),
        titleLarge = base.titleLarge.copy(fontFamily = AtkinsonHyperlegible, fontWeight = FontWeight.Bold, fontSize = 21.sp),
        titleMedium = base.titleMedium.copy(fontFamily = AtkinsonHyperlegible, fontWeight = FontWeight.Bold, fontSize = 18.sp),
        bodyLarge = base.bodyLarge.copy(fontFamily = AtkinsonHyperlegible, fontSize = 18.sp, lineHeight = 26.sp),
        bodyMedium = base.bodyMedium.copy(fontFamily = AtkinsonHyperlegible, fontSize = 17.sp, lineHeight = 24.sp),
        bodySmall = base.bodySmall.copy(fontFamily = AtkinsonHyperlegible, fontSize = 15.sp, lineHeight = 21.sp),
        labelLarge = base.labelLarge.copy(fontFamily = AtkinsonHyperlegible, fontWeight = FontWeight.Bold, fontSize = 17.sp),
        labelMedium = base.labelMedium.copy(fontFamily = AtkinsonHyperlegible, fontSize = 15.sp),
        labelSmall = base.labelSmall.copy(fontFamily = AtkinsonHyperlegible, fontSize = 13.sp),
    )
}

/**
 * Deliberately **not** using Material You dynamic colour.
 *
 * Android 12+ can theme an app from the user's wallpaper. Here that would mean the SOS button
 * is whatever colour their home screen happens to imply — lilac, sage, anything. The one
 * control that has to be unmistakable is not up for negotiation with a wallpaper.
 */
@Composable
fun GroundZeroTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkScheme else LightScheme,
        typography = MeshTypography,
        content = content,
    )
}

/** Sizes the layouts share, so "big enough" is defined once and not guessed per screen. */
object MeshDimens {
    /**
     * Android's minimum touch target is 48dp. Every control here is at least this, and the
     * SOS control is nearly four times it — a person can miss it by an inch and still hit it.
     */
    val MinTouch = 48
    val SosHeight = 180
    val Gutter = 20
    val Gap = 12
}

/** The one text style the SOS button uses. Kept here so nothing else can borrow it. */
val SosLabelStyle: TextStyle
    @Composable get() = MaterialTheme.typography.displayLarge
