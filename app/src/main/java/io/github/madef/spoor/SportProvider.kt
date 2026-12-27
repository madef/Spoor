package io.github.madef.spoor

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Porte d'entrée pour une autre application du téléphone (Serge, l'assistant vocal) : elle lit
 * ici les sorties de Spoor, de Strava et de Komoot réunies, et leur analyse, sans compte ni
 * réseau de son côté. Lecture seule.
 *
 * L'autre application appelle `ContentResolver.call(content://<appli>.sport, méthode, null,
 * Bundle("args" → JSON))` et reçoit `Bundle("json" → JSON)`. Méthodes : `sorties` (liste et
 * totaux par sport), `sortie` (détail, analyse et météo d'une sortie), `profil` (FTP, FC max, poids,
 * vélos).
 *
 * Seules les applications de [CALLERS] sont servies, reconnues par leur nom **et** par
 * l'empreinte de leur certificat de signature : la clé de test de Spoor est publique, une
 * permission « même signature » ne protégerait donc rien.
 */
class SportProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val c = context ?: return answer(error("Spoor n'est pas prêt."))
        if (!allowed(c)) return answer(error("Cette application n'est pas autorisée à lire les sorties de Spoor."))
        val args = runCatching { JSONObject(extras?.getString("args") ?: "{}") }.getOrDefault(JSONObject())
        val out = runCatching {
            when (method) {
                "sorties" -> rides(c, args)
                "sortie" -> ride(c, args)
                "profil" -> profile(c)
                else -> error("Méthode inconnue : $method. Méthodes : sorties, sortie, profil.")
            }
        }.getOrElse { error(it.message ?: it.javaClass.simpleName) }
        return answer(out)
    }

    private fun answer(o: JSONObject) = Bundle().apply { putString("json", o.toString()) }
    private fun error(message: String) = JSONObject().put("erreur", message)

    /** L'appelant est-il une application connue, signée par le certificat attendu ? */
    private fun allowed(c: Context): Boolean {
        val pkg = callingPackage ?: return false
        val wanted = CALLERS[pkg] ?: return false
        val info = runCatching { c.packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES) }.getOrNull() ?: return false
        val signers = info.signingInfo?.apkContentsSigners ?: return false
        return signers.any { s ->
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } == wanted
        }
    }

    // ---------- Liste ----------

    private fun all(c: Context): List<RemoteRides.Entry> = RemoteRides.merged(c, Rides.list(c))

    /** Sorties d'une période, d'un sport, d'un mot : les plus récentes d'abord, avec les totaux par sport. */
    private fun rides(c: Context, args: JSONObject): JSONObject {
        // Les nouvelles sorties de Strava et Komoot d'abord (au plus une fois toutes les 5 minutes).
        val warnings = mutableListOf<String>()
        runCatching { RemoteRides.sync(c, false, warnings) }
        val settings = Settings(c)
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val from = args.optString("depuis").takeIf { it.isNotBlank() }?.let { day.parse(it)?.time }
            ?: Long.MIN_VALUE
        val to = args.optString("jusqu_a").takeIf { it.isNotBlank() }?.let { day.parse(it)?.time?.plus(24 * 3600_000L) }
            ?: Long.MAX_VALUE
        val wantedSport = args.optString("sport").takeIf { it.isNotBlank() }?.let { w ->
            Sport.entries.firstOrNull { it.name.equals(w, true) || it.label.equals(w, true) }
                ?: return error("Sport inconnu : $w. Sports : ${Sport.entries.joinToString { it.name.lowercase(Locale.ROOT) }}.")
        }
        val filter = ListFilter(args.optString("texte"))
        val limit = args.optInt("limite", 30).coerceIn(1, 200)
        val found = all(c).filter { e ->
            val s = e.summary
            s.startMs in from until to && (wantedSport == null || s.kind == wantedSport) &&
                filter.matches(s.distanceM, listOf(nameOf(settings, e), s.bike, s.kind.label) + e.sources.map { it.label })
        }
        val totals = JSONArray()
        for (k in Sport.entries) {
            val of = found.map { it.summary }.filter { it.kind == k }
            if (of.isEmpty()) continue
            totals.put(JSONObject().put("sport", k.label).put("sorties", of.size)
                .put("km", round1(of.sumOf { it.distanceM } / 1000))
                .put("heures_en_mouvement", round1(of.sumOf { it.movingS } / 3600.0))
                .put("denivele_m", of.sumOf { it.gainM }.roundToInt()))
        }
        val list = JSONArray()
        for (e in found.take(limit)) list.put(summary(settings, e))
        val out = JSONObject().put("nombre", found.size).put("totaux_par_sport", totals).put("sorties", list)
        if (found.size > limit) out.put("note", "Seules les $limit plus récentes sont listées ; les totaux comptent les ${found.size}.")
        if (warnings.isNotEmpty()) out.put("avertissements", JSONArray(warnings))
        return out
    }

    private fun nameOf(settings: Settings, e: RemoteRides.Entry) =
        RideNames.of(settings, e.summary, e.title.takeIf { e.remoteOnly })

    /** Les chiffres d'une sortie, tels que la liste les montre. */
    private fun summary(settings: Settings, e: RemoteRides.Entry): JSONObject {
        val s = e.summary
        val o = JSONObject().put("id", s.name)
            .put("date", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(s.startMs)))
            .put("nom", nameOf(settings, e)).put("sport", s.kind.label)
            .put("sources", JSONArray(e.sources.map { it.label }))
            .put("km", round1(s.distanceM / 1000))
            .put("minutes_en_mouvement", s.movingS / 60).put("minutes_au_total", s.totalS / 60)
            .put("denivele_m", s.gainM.roundToInt())
        if (s.kind.onFoot) o.put("allure", Fmt.pace(s.distanceM, s.movingS)) else if (s.distanceM >= 50) o.put("vitesse_moyenne_kmh", round1(s.avgKmh))
        if (s.maxKmh > 0) o.put("vitesse_max_kmh", round1(s.maxKmh))
        o.putOpt("velo", s.bike).putOpt("puissance_moyenne_w", s.avgPower).putOpt("puissance_max_w", s.maxPower)
            .putOpt("fc_moyenne", s.avgHr).putOpt("fc_max", s.maxHr).putOpt("cadence_moyenne", s.avgCad)
        return o
    }

    // ---------- Détail ----------

    /** Une sortie et son analyse. Le tracé d'une sortie Strava ou Komoot est téléchargé au besoin. */
    private fun ride(c: Context, args: JSONObject): JSONObject {
        val id = args.optString("id")
        val entries = all(c)
        val e = entries.firstOrNull { it.summary.name == id } ?: return error("Sortie introuvable : $id. Prends l'id dans la liste des sorties.")
        val s = e.summary
        val out = summary(Settings(c), e)
        if (Rides.file(c, s.name) == null && e.remoteOnly) {
            runCatching { RemoteRides.download(c, s, e.title) }.onFailure {
                return out.put("analyse", JSONObject.NULL).put("note", "Pas de tracé pour cette sortie : ${it.message}")
            }
        }
        val t = TrackCache.get(c, s.name) ?: return out.put("analyse", JSONObject.NULL).put("note", "Tracé illisible.")
        val summaries = entries.map { it.summary }
        val (ftp, ftpEst) = SportProfile.ftpFor(c, s.startMs)
        val (hrMax, hrEst) = SportProfile.hrMaxFor(c, s.startMs, summaries)
        val a = RideAnalysis.of(t, if (s.kind == Sport.BIKE) ftp else null, hrMax)
        val an = JSONObject()
        an.put("denivele_positif_m", a.gainM.roundToInt()).put("denivele_negatif_m", a.lossM.roundToInt())
            .put("vitesse_moyenne_kmh", round1(a.avgKmh)).put("vitesse_max_kmh", round1(a.maxKmh))
        if (a.pow != null) {
            val p = JSONObject().put("estimee", a.powerEstimated)
                .putOpt("moyenne_w", a.avgPower).putOpt("max_w", a.maxPower).putOpt("normalisee_w", a.np)
                .putOpt("energie_kj", a.kj).putOpt("charge", a.load)
            a.intensity?.let { p.put("intensite", round2(it)) }
            if (ftp != null) p.put("ftp_w", ftp).put("ftp_estimee", ftpEst)
            val best = JSONObject()
            RideAnalysis.DURATIONS.forEachIndexed { k, d -> if (a.curve[k] > 0) best.put(RideAnalysis.durationLabel(d), a.curve[k]) }
            if (best.length() > 0) p.put("meilleurs_efforts_w", best)
            a.powerZones?.let { z -> p.put("temps_par_zone_pct", zones(z, RideAnalysis.POWER_ZONE_NAMES)) }
            an.put("puissance", p)
        }
        if (a.avgHr != null) {
            val h = JSONObject().put("moyenne", a.avgHr).putOpt("max", a.maxHrRide).putOpt("derive_pct", a.hrDrift)
            if (hrMax != null) h.put("fc_max_de_reference", hrMax).put("fc_max_estimee", hrEst)
            a.hrZones?.let { z -> h.put("temps_par_zone_pct", zones(z, RideAnalysis.HR_ZONE_NAMES)) }
            a.efficiency?.let { h.put("watts_par_battement", round2(it)) }
            an.put("cardio", h)
        }
        if (a.avgCad != null) an.put("cadence", JSONObject().put("moyenne", a.avgCad).putOpt("max", a.maxCad).putOpt("roue_libre_pct", a.freewheelPct))
        if (a.climbs.isNotEmpty()) {
            val climbs = JSONArray()
            for (k in a.climbs.sortedByDescending { it.gainM }.take(8)) {
                val o = JSONObject().put("au_km", round1(t.cum[k.from] / 1000)).put("longueur_km", round1(k.lengthM / 1000))
                    .put("denivele_m", k.gainM.roundToInt()).put("pente_pct", round1(k.grade))
                    .putOpt("minutes", k.durationS?.let { it / 60 }).putOpt("puissance_w", k.avgPower).putOpt("fc", k.avgHr)
                k.vam?.let { o.put("vam_m_h", it.roundToInt()) }
                climbs.put(o)
            }
            an.put("montees", climbs)
        }
        if (a.stops.isNotEmpty()) an.put("arrets_de_plus_d_une_minute", JSONObject().put("nombre", a.stops.size).put("minutes", a.stops.sumOf { it.durationS } / 60))
        weather(c, s.name, t, s.kind)?.let { an.put("meteo", it) }
        return out.put("analyse", an)
    }

    /**
     * Météo observée pendant la sortie (Open-Meteo, gardée une fois lue) : températures, vent,
     * pluie, et à vélo le temps que le vent a coûté. Nul sans heures dans le tracé ou sans réseau.
     */
    private fun weather(c: Context, name: String, t: RideTrack, kind: Sport): JSONObject? = runCatching {
        val f = RideWeather.cached(c, name) ?: RideWeather.fetch(c, name, t)
        val p = RideWeather.observed(t, f)
        val sum = RideWeather.summary(t, f, p)
        val o = JSONObject()
            .put("temperature_min", round1(sum.tempMin)).put("temperature_max", round1(sum.tempMax))
            .put("ressenti_min", round1(sum.feelMin))
            .put("vent_moyen_kmh", sum.windAvg.roundToInt()).put("vent_venant_de", RideWeather.compass(sum.windFrom))
            .put("rafales_max_kmh", sum.gustMax.roundToInt())
            .put("pluie_mm", round1(sum.rainMm))
            .put("vent_de_face_pct", sum.facePct).put("vent_de_cote_pct", sum.sidePct).put("vent_de_dos_pct", sum.backPct)
        if (kind == Sport.BIKE) RideWeather.windCostS(t, p)?.let { o.put("minutes_perdues_au_vent_estimees", round1(it / 60.0)) }
        o
    }.getOrNull()

    private fun zones(shares: DoubleArray, names: List<String>): JSONObject {
        val o = JSONObject()
        shares.forEachIndexed { i, v -> o.put("z${i + 1} ${names[i]}", (v * 100).roundToInt()) }
        return o
    }

    // ---------- Profil ----------

    private fun profile(c: Context): JSONObject {
        val settings = Settings(c)
        val now = System.currentTimeMillis()
        val summaries = all(c).map { it.summary }
        val (ftp, ftpEst) = SportProfile.ftpFor(c, now)
        val (hrMax, hrEst) = SportProfile.hrMaxFor(c, now, summaries)
        val out = JSONObject().put("poids_cycliste_kg", settings.riderKg)
        if (ftp != null) out.put("ftp_w", ftp).put("ftp_estimee", ftpEst)
        if (hrMax != null) out.put("fc_max", hrMax).put("fc_max_estimee", hrEst)
        val bikes = JSONArray()
        for (b in settings.bikes) bikes.put(JSONObject().put("nom", b.name).put("type", b.type.label).put("poids_kg", b.weightKg))
        out.put("velos", bikes)
        val year = java.util.Calendar.getInstance().apply { set(get(java.util.Calendar.YEAR), 0, 1, 0, 0, 0) }.timeInMillis
        val best = SportProfile.yearBest(c, now, "")
        val curve = JSONObject()
        RideAnalysis.DURATIONS.forEachIndexed { k, d -> if (best[k] > 0) curve.put(RideAnalysis.durationLabel(d), best[k]) }
        if (curve.length() > 0) out.put("meilleurs_efforts_de_l_annee_w", curve)
        out.put("sorties_cette_annee", summaries.count { it.startMs >= year })
        return out
    }

    private fun round1(v: Double) = Math.round(v * 10) / 10.0
    private fun round2(v: Double) = Math.round(v * 100) / 100.0

    // Pas un fournisseur de tables : tout passe par `call`.
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    companion object {
        /** Applications servies : nom du paquet → empreinte SHA-256 de son certificat de signature. */
        private val CALLERS = mapOf(
            "fr.serge.app" to "6e5ea1fab060fd9d782c8470ca3f0091342edeab2d9ae50fe59c15d22576ef5f",
        )
    }
}
