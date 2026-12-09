package com.wdr.readestx6d.ui

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.animation.Interpolator
import androidx.core.view.animation.PathInterpolatorCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce

/**
 * Material 3 Expressive (M3E) motion primitives calibrated for MT6752 + Mali-T760 MP2 (Android 5.1).
 *
 * Uses exclusively GPU-composited transform properties (scaleX, scaleY, translationY, alpha)
 * and real SpringAnimation physics — zero layout passes, zero blur layers.
 * Every helper honors [enabled] so turning off the bookshelf Motion toggle gives instant 0ms UI.
 */
object M3eMotion {

    // Official Material 3 Emphasized Decelerate & Accelerate curves
    val EMPHASIZED_DECELERATE: Interpolator =
        PathInterpolatorCompat.create(0.05f, 0.7f, 0.1f, 1.0f)

    val EMPHASIZED_ACCELERATE: Interpolator =
        PathInterpolatorCompat.create(0.3f, 0.0f, 0.8f, 0.15f)

    /**
     * Expressive tactile press scale (1.0 -> pressedScale -> spring back to 1.0).
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attachSpringPress(
        view: View,
        isEnabled: () -> Boolean,
        pressedScale: Float = 0.95f
    ) {
        view.setOnTouchListener { v, event ->
            if (!isEnabled()) {
                if (v.scaleX != 1f || v.scaleY != 1f) {
                    v.scaleX = 1f
                    v.scaleY = 1f
                }
                return@setOnTouchListener false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(pressedScale)
                        .scaleY(pressedScale)
                        .setDuration(90L)
                        .setInterpolator(EMPHASIZED_DECELERATE)
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().cancel()
                    springScaleTo(v, 1f, SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY, SpringForce.STIFFNESS_MEDIUM)
                }
            }
            false
        }
    }

    /**
     * Playful M3E spring pop (e.g. toggling the bookshelf Motion pill or theme swatch).
     */
    fun springPop(view: View, enabled: Boolean, fromScale: Float = 0.90f) {
        view.animate().cancel()
        if (!enabled) {
            view.scaleX = 1f
            view.scaleY = 1f
            return
        }
        view.scaleX = fromScale
        view.scaleY = fromScale
        springScaleTo(view, 1f, SpringForce.DAMPING_RATIO_MEDIUM_BOUNCY, SpringForce.STIFFNESS_MEDIUM)
    }

    /**
     * Subtle staggered expressive rise-in for visible bookshelf items.
     */
    fun staggerEnter(view: View, position: Int, enabled: Boolean) {
        view.animate().cancel()
        if (!enabled) {
            view.alpha = 1f
            view.translationY = 0f
            view.scaleX = 1f
            view.scaleY = 1f
            return
        }
        val capped = position.coerceIn(0, 7)
        val density = view.resources.displayMetrics.density
        view.alpha = 0f
        view.translationY = 18f * density
        view.scaleX = 0.96f
        view.scaleY = 0.96f
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setStartDelay(capped * 24L)
            .setDuration(260L)
            .setInterpolator(EMPHASIZED_DECELERATE)
            .start()
    }

    /**
     * Expressive floating HUD bar slide-in / slide-out (GPU translationY + alpha only).
     */
    fun setFloatingBarVisible(
        view: View,
        visible: Boolean,
        slideFromTop: Boolean,
        enabled: Boolean
    ) {
        view.animate().cancel()
        val density = view.resources.displayMetrics.density
        val hiddenOffset = (if (slideFromTop) -28f else 28f) * density

        if (!enabled) {
            view.translationY = 0f
            view.alpha = 1f
            view.visibility = if (visible) View.VISIBLE else View.GONE
            return
        }

        if (visible) {
            if (view.visibility != View.VISIBLE) {
                view.alpha = 0f
                view.translationY = hiddenOffset
                view.visibility = View.VISIBLE
            }
            view.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(220L)
                .setInterpolator(EMPHASIZED_DECELERATE)
                .withEndAction(null)
                .start()
        } else {
            if (view.visibility != View.VISIBLE) return
            view.animate()
                .alpha(0f)
                .translationY(hiddenOffset)
                .setDuration(150L)
                .setInterpolator(EMPHASIZED_ACCELERATE)
                .withEndAction {
                    view.visibility = View.GONE
                    view.translationY = 0f
                    view.alpha = 1f
                }
                .start()
        }
    }

    private fun springScaleTo(
        view: View,
        target: Float,
        damping: Float,
        stiffness: Float
    ) {
        SpringAnimation(view, DynamicAnimation.SCALE_X, target).apply {
            spring.dampingRatio = damping
            spring.stiffness = stiffness
            start()
        }
        SpringAnimation(view, DynamicAnimation.SCALE_Y, target).apply {
            spring.dampingRatio = damping
            spring.stiffness = stiffness
            start()
        }
    }
}
