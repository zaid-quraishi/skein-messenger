package chat.skein.ui

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedContentTransitionScope.SlideDirection
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut

/**
 * The app's screen motion: Material's shared axis X. A push slides the new screen in a fifth
 * of the way from the end edge while it fades in, over 250ms, and the old one out toward the
 * start; a pop is the mirror. The container's slides follow the layout direction, so a
 * right-to-left screen pushes from the left. It replaced a 700ms cross-fade.
 */
internal object NavMotion {
    const val DURATION_MS = 250
    const val SHIFT = 5
}

internal fun AnimatedContentTransitionScope<*>.navEnter(): EnterTransition =
    slideIntoContainer(SlideDirection.Start, tween(NavMotion.DURATION_MS)) { it / NavMotion.SHIFT } +
        fadeIn(tween(NavMotion.DURATION_MS))

internal fun AnimatedContentTransitionScope<*>.navExit(): ExitTransition =
    slideOutOfContainer(SlideDirection.Start, tween(NavMotion.DURATION_MS)) { it / NavMotion.SHIFT } +
        fadeOut(tween(NavMotion.DURATION_MS))

internal fun AnimatedContentTransitionScope<*>.navPopEnter(): EnterTransition =
    slideIntoContainer(SlideDirection.End, tween(NavMotion.DURATION_MS)) { it / NavMotion.SHIFT } +
        fadeIn(tween(NavMotion.DURATION_MS))

internal fun AnimatedContentTransitionScope<*>.navPopExit(): ExitTransition =
    slideOutOfContainer(SlideDirection.End, tween(NavMotion.DURATION_MS)) { it / NavMotion.SHIFT } +
        fadeOut(tween(NavMotion.DURATION_MS))
