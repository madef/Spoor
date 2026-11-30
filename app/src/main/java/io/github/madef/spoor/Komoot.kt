package io.github.madef.spoor

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Connecteur Komoot par l'API interne de leurs applis (api.komoot.de), non documentée :
 * Komoot peut la changer ou la couper à tout moment. Même méthode que KomootGPX
 * (github.com/timschneeb/KomootGPX) : une connexion e-mail + mot de passe renvoie l'identifiant
 * de l'utilisateur et un jeton ; les appels suivants utilisent ce jeton en Basic.
 * Le mot de passe n'est jamais gardé ; le jeton est chiffré par une clé du Keystore Android.
 */
class Komoot(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("komoot", Context.MODE_PRIVATE)

    var userId: String
        get() = prefs.getString("userId", "")!!
        private set(v) = prefs.edit().putString("userId", v).apply()
    var displayName: String
        get() = prefs.getString("name", "")!!
        private set(v) = prefs.edit().putString("name", v).apply()

    private var token: String
        get() = prefs.getString("token", null)?.let { runCatching { decrypt(it) }.getOrNull() } ?: ""
        set(v) = prefs.edit().putString("token", encrypt(v)).apply()

    val connected: Boolean get() = userId.isNotEmpty() && prefs.contains("token")

    fun disconnect() {
        prefs.edit().clear().apply()
    }

    /** Connexion (hors du fil principal). Le mot de passe ne sert qu'à cet appel. */
    fun login(email: String, password: String) {
        val conn = URL("https://api.komoot.de/v006/account/email/${email.trim()}/").openConnection() as HttpURLConnection
        conn.setRequestProperty("Authorization", basic(email.trim(), password))
        val json = try {
            JSONObject(read(conn))
        } catch (e: KomootError) {
            if (e.code == 401 || e.code == 403) throw KomootError(e.code,
                "Komoot refuse l'e-mail ou le mot de passe. Si tu te connectes à Komoot avec Google, Apple ou Facebook, " +
                    "crée d'abord un mot de passe Komoot (komoot.com → Paramètres → Mot de passe).")
            throw e
        }
        val id = json.optString("username")
        val tok = json.optString("password")
        if (id.isEmpty() || tok.isEmpty()) throw KomootError(0, "Réponse de Komoot inattendue : l'API a peut-être changé.")
        token = tok
        userId = id
        displayName = json.optJSONObject("user")?.let { it.optString("displayname").ifEmpty { it.optString("display_name") } } ?: ""
    }

    class TourSummary(val id: String, val name: String, val distanceM: Double, val gainM: Double, val sport: String, val date: String)

    /** Tours prévus du compte, du plus récent au plus ancien. */
    fun plannedTours(): List<TourSummary> {
        val out = ArrayList<TourSummary>()
        var url: String? = "https://api.komoot.de/v007/users/$userId/tours/?type=tour_planned&sort_field=date&sort_direction=desc&limit=100&page=0"
        var pages = 0
        while (url != null && pages++ < 20) {
            val json = getJson(url)
            val tours = json.optJSONObject("_embedded")?.optJSONArray("tours")
            if (tours != null) for (i in 0 until tours.length()) {
                val t = tours.getJSONObject(i)
                if (t.optString("type", "tour_planned") != "tour_planned") continue
                out += TourSummary(t.get("id").toString(), t.optString("name", "Tour Komoot"), t.optDouble("distance", 0.0),
                    t.optDouble("elevation_up", 0.0), t.optString("sport"), t.optString("date").take(10))
            }
            url = json.optJSONObject("_links")?.optJSONObject("next")?.optString("href")?.takeIf { it.startsWith("https://") }
        }
        return out
    }

    /** Tracé d'un tour, converti en GPX pour passer par l'import commun des itinéraires. */
    fun tourGpx(id: String, name: String): String {
        val json = getJson("https://api.komoot.de/v007/tours/$id?_embedded=coordinates&format=coordinate_array")
        val items = json.optJSONObject("_embedded")?.optJSONObject("coordinates")?.optJSONArray("items")
            ?: getJson("https://api.komoot.de/v007/tours/$id/coordinates").optJSONArray("items")
            ?: throw KomootError(0, "Komoot n'a pas renvoyé le tracé de ce tour.")
        val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<gpx version=\"1.1\" creator=\"Spoor\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n<trk><name>")
            .append(xml(json.optString("name", name))).append("</name><trkseg>\n")
        for (i in 0 until items.length()) {
            val p = items.getJSONObject(i)
            sb.append("<trkpt lat=\"").append(p.getDouble("lat")).append("\" lon=\"").append(p.getDouble("lng")).append("\">")
            if (p.has("alt")) sb.append("<ele>").append(p.getDouble("alt")).append("</ele>")
            sb.append("</trkpt>\n")
        }
        if (items.length() < 2) throw KomootError(0, "Tracé vide.")
        return sb.append("</trkseg></trk>\n</gpx>\n").toString()
    }

    class KomootError(val code: Int, message: String) : Exception(message)

    private fun getJson(url: String): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.setRequestProperty("Authorization", basic(userId, token))
        conn.setRequestProperty("Accept", "application/hal+json, application/json")
        try {
            return JSONObject(read(conn))
        } catch (e: KomootError) {
            if (e.code == 401) throw KomootError(401, "Komoot n'accepte plus la connexion : déconnecte puis reconnecte Komoot.")
            throw e
        }
    }

    private fun read(conn: HttpURLConnection): String {
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        try {
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
            if (code !in 200..299) throw KomootError(code, "Komoot a répondu $code : ${text.take(200)}")
            return text
        } finally {
            conn.disconnect()
        }
    }

    private fun basic(user: String, pass: String) =
        "Basic " + Base64.encodeToString("$user:$pass".toByteArray(), Base64.NO_WRAP)

    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    // --- Chiffrement du jeton (AES-GCM, clé non exportable du Keystore Android) ---

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build())
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val iv = Base64.encodeToString(c.iv, Base64.NO_WRAP)
        return iv + ":" + Base64.encodeToString(c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String {
        val (iv, data) = stored.split(":", limit = 2)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        return String(c.doFinal(Base64.decode(data, Base64.NO_WRAP)))
    }

    companion object {
        private const val KEY_ALIAS = "spoor-komoot"

        fun sportLabel(s: String) = when (s) {
            "touringbicycle" -> "vélo"
            "e_touringbicycle" -> "VAE"
            "racebike", "e_racebike" -> "route"
            "mtb_easy", "e_mtb_easy" -> "gravel"
            "mtb", "e_mtb", "mtb_advanced", "e_mtb_advanced", "downhillbike" -> "VTT"
            "hike", "mountaineering" -> "rando"
            "jogging" -> "course"
            else -> s
        }
    }
}
