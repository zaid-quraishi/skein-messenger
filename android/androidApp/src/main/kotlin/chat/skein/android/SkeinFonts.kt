package chat.skein.android

import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight

/**
 * Manrope, instanced to four static weights from the variable master (OFL). Lives in
 * `:androidApp` because font resources need an Android `R`; the shared theme takes the family
 * as a parameter so `:shared` stays resource-free and JVM tests pay nothing.
 */
object SkeinFonts {
    val manrope: FontFamily = FontFamily(
        Font(R.font.manrope_400, FontWeight.Normal),
        Font(R.font.manrope_500, FontWeight.Medium),
        Font(R.font.manrope_600, FontWeight.SemiBold),
        Font(R.font.manrope_800, FontWeight.ExtraBold),
    )
}
