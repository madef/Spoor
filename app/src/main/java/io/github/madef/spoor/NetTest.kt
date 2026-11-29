package io.github.madef.spoor

import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import kotlin.concurrent.thread

/** Teste la résolution DNS et l'accès HTTP aux serveurs utilisés par Spoor ; résultat dans le journal. */
object NetTest {
    private val targets = listOf(
        "https://github.com/madef/Spoor/releases/download/test/version.txt",
        "https://api.github.com/repos/madef/Spoor",
        "https://api.open-meteo.com/v1/forecast?latitude=48.85&longitude=2.35&current=temperature_2m",
        "https://www.google.com/generate_204",
    )

    fun run() {
        Hub.log("Test réseau…")
        thread(name = "spoor-test-reseau") {
            for (t in targets) {
                val host = URL(t).host
                val dns = try {
                    InetAddress.getAllByName(host).joinToString { it.hostAddress ?: "?" }
                } catch (e: Exception) {
                    Hub.log("RÉSEAU $host : DNS en échec (${e.javaClass.simpleName} : ${e.message})")
                    continue
                }
                try {
                    val c = URL(t).openConnection() as HttpURLConnection
                    c.connectTimeout = 8000
                    c.readTimeout = 8000
                    val code = c.responseCode
                    c.disconnect()
                    Hub.log("RÉSEAU $host : OK, HTTP $code ($dns)")
                } catch (e: Exception) {
                    Hub.log("RÉSEAU $host : DNS OK ($dns) mais connexion en échec : ${e.message}")
                }
            }
        }
    }
}
