package io.github.madef.spoor

import android.os.Handler
import android.os.SystemClock

/**
 * Transforme les passages « proche / loin » du capteur de proximité en gestes :
 * passage simple, double passage, main posée.
 *
 * Le passage simple n'est confirmé qu'après le délai de double passage, d'où un
 * léger retard voulu sur cette action.
 */
class ProximityGestures(
    private val handler: Handler,
    private val settings: Settings,
    private val onGesture: (Gesture, String) -> Unit,
) {
    private var near = false
    private var nearSince = 0L
    private var passes = 0
    private var holdFired = false

    private val holdRunnable = Runnable {
        holdFired = true
        passes = 0
        handler.removeCallbacks(finishPasses)
        onGesture(Gesture.HOLD, "main posée ≥ ${settings.holdMs} ms")
    }

    private val finishPasses = Runnable {
        val n = passes
        passes = 0
        when {
            n == 1 -> onGesture(Gesture.SINGLE, "1 passage")
            n >= 2 -> onGesture(Gesture.DOUBLE, "$n passages")
        }
    }

    /** À appeler à chaque mesure du capteur ; ignore les mesures qui ne changent pas l'état. */
    fun onSample(isNear: Boolean): Long? {
        if (isNear == near) return null
        near = isNear
        val now = SystemClock.elapsedRealtime()
        return if (isNear) {
            nearSince = now
            holdFired = false
            handler.removeCallbacks(finishPasses)
            handler.postDelayed(holdRunnable, settings.holdMs)
            null
        } else {
            handler.removeCallbacks(holdRunnable)
            val duration = now - nearSince
            if (!holdFired) {
                if (duration <= settings.maxPassMs) {
                    passes++
                    if (passes >= 2) {
                        handler.removeCallbacks(finishPasses)
                        finishPasses.run()
                    } else {
                        handler.postDelayed(finishPasses, settings.doubleWindowMs)
                    }
                } else {
                    // Trop long pour un passage, trop court pour « main posée » : ignoré.
                    passes = 0
                    handler.removeCallbacks(finishPasses)
                }
            }
            duration
        }
    }

    fun cancel() {
        handler.removeCallbacks(holdRunnable)
        handler.removeCallbacks(finishPasses)
        passes = 0
    }
}
