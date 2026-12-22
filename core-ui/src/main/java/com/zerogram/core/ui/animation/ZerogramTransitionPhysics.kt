package com.zerogram.core.ui.animation

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically

/**
 * Standardized Material 3 Expressive-aligned spring physics for Zerogram UI transitions.
 */
object ZerogramTransitionPhysics {

    fun <T> iosSpring(): FiniteAnimationSpec<T> = spring(
        dampingRatio = 0.8f,
        stiffness = 380f
    )

    private fun <T> fastSpatialSpring(): FiniteAnimationSpec<T> = spring(
        dampingRatio = 0.8f,
        stiffness = 800f
    )

    private fun <T> effectsSpring(): FiniteAnimationSpec<T> = spring(
        dampingRatio = 1.0f,
        stiffness = 1600f
    )

    val bottomBarEnter: EnterTransition
        get() = slideInVertically(
            initialOffsetY = { fullHeight: Int -> fullHeight },
            animationSpec = iosSpring()
        ) + expandVertically(
            animationSpec = iosSpring()
        ) + fadeIn(
            animationSpec = effectsSpring()
        )

    val bottomBarExit: ExitTransition
        get() = slideOutVertically(
            targetOffsetY = { fullHeight: Int -> fullHeight },
            animationSpec = fastSpatialSpring()
        ) + shrinkVertically(
            animationSpec = fastSpatialSpring()
        ) + fadeOut(
            animationSpec = effectsSpring()
        )

    val topBarEnter: EnterTransition
        get() = slideInVertically(
            initialOffsetY = { fullHeight: Int -> -fullHeight },
            animationSpec = iosSpring()
        ) + fadeIn(
            animationSpec = effectsSpring()
        )

    val topBarExit: ExitTransition
        get() = slideOutVertically(
            targetOffsetY = { fullHeight: Int -> -fullHeight },
            animationSpec = fastSpatialSpring()
        ) + fadeOut(
            animationSpec = effectsSpring()
        )
}
