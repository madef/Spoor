package io.github.madef.spoor

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Mise à jour automatique depuis la release « test » du dépôt GitHub : compare le numéro
 * de build, télécharge l'APK et lance l'installation (Android demande confirmation).
 */
object Updater {
    // Fichiers publiés sur github.com (pas d'appel à api.github.com, souvent filtré par les bloqueurs DNS).
    // La variante « Spoor Nav » (identifiant .nav) suit sa propre release, sans toucher à « test ».
    private fun isNav(context: Context) = context.packageName.endsWith(".nav")
    private fun versionUrl(context: Context) = if (isNav(context))
        "https://github.com/madef/Spoor/releases/download/nav/version.txt"
    else "https://github.com/madef/Spoor/releases/download/test/version.txt"
    private fun apkUrl(context: Context) = if (isNav(context))
        "https://github.com/madef/Spoor/releases/download/nav/spoor-nav.apk"
    else "https://github.com/madef/Spoor/releases/download/test/spoor-test.apk"
    private val main = Handler(Looper.getMainLooper())

    class Release(val build: Int, val apkUrl: String, val sizeBytes: Long)

    private fun installedBuild(context: Context): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode

    /** Lit le numéro du dernier build (hors du fil principal). Renvoie null si rien de plus récent. */
    private fun fetchNewer(context: Context): Release? {
        val conn = URL(versionUrl(context)).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        try {
            if (conn.responseCode != 200) throw IllegalStateException("GitHub a répondu ${conn.responseCode}")
            val build = conn.inputStream.bufferedReader().readText().trim().toInt()
            return if (build > installedBuild(context)) Release(build, apkUrl(context), 0) else null
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Cherche une mise à jour et propose de l'installer.
     * [quiet] : ne rien afficher s'il n'y a rien de nouveau ou en cas d'erreur.
     */
    fun check(activity: Activity, quiet: Boolean) {
        thread(name = "spoor-maj") {
            val result = runCatching { fetchNewer(activity) }
            main.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                val release = result.getOrNull()
                when {
                    result.isFailure -> if (!quiet) {
                        Toast.makeText(activity, "Recherche impossible : ${result.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                    }
                    release == null -> if (!quiet) {
                        Toast.makeText(activity, "Spoor est à jour (build ${installedBuild(activity)})", Toast.LENGTH_SHORT).show()
                    }
                    else -> AlertDialog.Builder(activity)
                        .setTitle("Nouvelle version")
                        .setMessage("Le build ${release.build} est disponible (installé : ${installedBuild(activity)}). L'installer maintenant ?")
                        .setPositiveButton("Installer") { _, _ -> download(activity, release) }
                        .setNegativeButton("Plus tard", null)
                        .show()
                }
            }
        }
    }

    private fun download(activity: Activity, release: Release) {
        val ctx = activity.applicationContext
        Toast.makeText(activity, "Téléchargement du build ${release.build}…", Toast.LENGTH_SHORT).show()
        thread(name = "spoor-telechargement") {
            val result = runCatching {
                val file = File(ctx.cacheDir, "spoor-update.apk")
                val conn = URL(release.apkUrl).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 15_000
                conn.readTimeout = 30_000
                try {
                    if (conn.responseCode != 200) throw IllegalStateException("téléchargement refusé (${conn.responseCode})")
                    conn.inputStream.use { input -> file.outputStream().use { input.copyTo(it) } }
                } finally {
                    conn.disconnect()
                }
                install(ctx, file)
            }
            main.post {
                result.exceptionOrNull()?.let {
                    Toast.makeText(ctx, "Mise à jour impossible : ${it.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun install(ctx: Context, apk: File) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("spoor.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(ctx, InstallReceiver::class.java)
            val pi = PendingIntent.getBroadcast(ctx, sessionId, intent, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            session.commit(pi.intentSender)
        }
    }
}

/** Reçoit l'état de l'installation et affiche la confirmation demandée par Android. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(confirm)
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "échec"
                Toast.makeText(context, "Installation non faite : $msg", Toast.LENGTH_LONG).show()
            }
        }
    }
}
