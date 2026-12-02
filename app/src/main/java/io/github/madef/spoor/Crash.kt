package io.github.madef.spoor

import android.content.Context
import java.io.File

/** Garde la trace du dernier plantage (files/plantage.txt) pour pouvoir l'afficher ensuite. */
object Crash {
    @Volatile private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                File(app.filesDir, "plantage.txt").writeText("${System.currentTimeMillis()}\n${t.name}\n${android.util.Log.getStackTraceString(e)}")
            }
            previous?.uncaughtException(t, e)
        }
    }

    /** Dernier plantage de moins de [maxAgeMs] : (heure, texte). */
    fun last(context: Context, maxAgeMs: Long = 86_400_000L): Pair<Long, String>? {
        val f = File(context.filesDir, "plantage.txt")
        if (!f.isFile) return null
        val lines = f.readText().lines()
        val at = lines.firstOrNull()?.toLongOrNull() ?: return null
        if (System.currentTimeMillis() - at > maxAgeMs) return null
        return at to lines.drop(1).joinToString("\n")
    }

    fun clear(context: Context) { File(context.filesDir, "plantage.txt").delete() }
}
