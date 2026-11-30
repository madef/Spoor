package io.github.madef.spoor

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings as AndroidSettings

/**
 * Pendant une sortie, remet l'écran de sortie au premier plan quand une autre appli l'a recouvert.
 * Android n'autorise ce lancement depuis l'arrière-plan qu'avec l'autorisation
 * « Afficher par-dessus les autres applis ». On attend que l'écran soit allumé et déverrouillé,
 * sans appel en cours, et on ne fait rien si un autre écran de Spoor est ouvert.
 */
object ReturnToRide {
    private val handler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    @Volatile var rideShown = false

    private val check = object : Runnable {
        override fun run() {
            val c = appContext ?: return
            if (!Hub.serviceRunning || rideShown) return
            val delay = Settings(c).returnToRideS * 1000
            if (delay <= 0) return
            if (!canReturn(c)) {
                handler.postDelayed(this, delay)
                return
            }
            try {
                c.startActivity(
                    Intent(c, RideActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                )
                Hub.log("Retour automatique à l'écran de sortie")
            } catch (e: Exception) {
                Hub.log("Retour à l'écran de sortie impossible : ${e.message}")
            }
        }
    }

    fun allowed(context: Context) = AndroidSettings.canDrawOverlays(context)

    /** Appelé quand l'écran de sortie passe en arrière-plan. */
    fun onRideHidden(context: Context) {
        rideShown = false
        appContext = context.applicationContext
        handler.removeCallbacks(check)
        val delay = Settings(context).returnToRideS * 1000
        if (delay > 0 && Hub.serviceRunning) handler.postDelayed(check, delay)
    }

    fun onRideShown() {
        rideShown = true
        handler.removeCallbacks(check)
    }

    fun cancel() {
        handler.removeCallbacks(check)
    }

    private fun canReturn(c: Context): Boolean {
        if (!allowed(c)) return false
        // Écran éteint ou verrouillé : on ne rallume rien, on réessaiera.
        if (!c.getSystemService(PowerManager::class.java).isInteractive) return false
        if (c.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return false
        // Appel téléphonique ou visio : ne pas l'interrompre.
        val mode = c.getSystemService(AudioManager::class.java).mode
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_RINGTONE) return false
        // Un autre écran de Spoor est affiché (réglages, capteurs…) : on le laisse.
        val me = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(me)
        if (me.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) return false
        return true
    }
}
