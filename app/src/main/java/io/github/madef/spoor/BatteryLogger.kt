package io.github.madef.spoor

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Mesure d'autonomie : toutes les 30 s, pourcentage, courant, tension et température de la
 * batterie, avec l'état de l'écran et du GPS. CSV copié dans Téléchargements/Spoor à la fin.
 */
class BatteryLogger(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private val bm = context.getSystemService(BatteryManager::class.java)
    private val pm = context.getSystemService(PowerManager::class.java)
    private val startDate = Date()
    private val startClock = SystemClock.elapsedRealtime()
    private val file = File(File(context.filesDir, "sorties").apply { mkdirs() }, "batterie-en-cours.csv")
    private var writer: FileWriter? = null
    private var startPercent = -1
    private var lastPercent = -1
    private var mwSum = 0.0
    private var samples = 0
    private val time = SimpleDateFormat("HH:mm:ss", Locale.FRANCE)

    private val tick = object : Runnable {
        override fun run() {
            sample()
            handler.postDelayed(this, 30_000)
        }
    }

    fun start() {
        writer = FileWriter(file, false).apply {
            write("heure;minutes;pourcentage;courant_mA;tension_V;puissance_mW;temperature_C;ecran;gps;pause\n")
        }
        handler.post(tick)
    }

    private fun sample() {
        val w = writer ?: return
        val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val percent = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        // Selon les téléphones, current_now est en µA ou en mA, et son signe varie.
        val rawCurrent = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0
        val currentMa = kotlin.math.abs(if (kotlin.math.abs(rawCurrent) > 20_000) rawCurrent / 1000.0 else rawCurrent.toDouble())
        val volts = (sticky?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0) / 1000.0
        val temp = (sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val mw = currentMa * volts
        if (startPercent < 0) startPercent = percent
        lastPercent = percent
        mwSum += mw
        samples++
        val minutes = (SystemClock.elapsedRealtime() - startClock) / 60_000.0
        w.write(String.format(Locale.US, "%s;%.1f;%d;%.0f;%.3f;%.0f;%.1f;%s;%s;%s\n",
            time.format(Date()), minutes, percent, currentMa, volts, mw, temp,
            if (pm?.isInteractive == true) "allume" else "eteint",
            if (Hub.gpsFresh) "fix" else "sans", if (Hub.paused) "oui" else "non"))
        w.flush()
    }

    /** Arrête le relevé, copie le CSV et renvoie un bilan lisible. */
    fun finish(): String? {
        handler.removeCallbacks(tick)
        sample()
        val w = writer ?: return null
        writer = null
        w.close()
        val hours = (SystemClock.elapsedRealtime() - startClock) / 3_600_000.0
        val used = startPercent - lastPercent
        val name = "spoor-" + SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.FRANCE).format(startDate) + "-batterie.csv"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/csv")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Spoor")
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        if (uri != null) context.contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
        val avgMw = if (samples > 0) mwSum / samples else 0.0
        val perHour = if (hours > 0.05) used / hours else null
        return buildString {
            append(String.format(Locale.FRANCE, "Batterie : %d %% en %.1f h", used, hours))
            if (perHour != null) append(String.format(Locale.FRANCE, " (%.1f %%/h, autonomie ≈ %.0f h)", perHour, if (perHour > 0) 100 / perHour else 0.0))
            append(String.format(Locale.FRANCE, ", %.0f mW en moyenne. Détail : Téléchargements/Spoor/%s", avgMw, name))
        }
    }
}
