package nl.timvanbergen.haard

import android.os.Handler
import android.os.HandlerThread
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Spraakherkenning op de tablet zelf (Vosk, klein Nederlands model). De herkenner mag alleen kiezen uit de
 * commando's van [Zinnen]: snel en zeker voor "doe het licht uit"; iets anders verstaat hij bewust niet.
 * Alles op één eigen draad; een uitkomst komt pas als het laatste geluid verwerkt is.
 */
object Verstaan {

    private val draad = HandlerThread("verstaan").apply { start() }
    private val h = Handler(draad.looper)
    @Volatile private var model: Model? = null
    private var vast: Recognizer? = null
    @Volatile private var zinnen: Map<String, String> = emptyMap()
    // Dezelfde zinnen, maar alleen met woorden die Vosk kent (zie [kenbaar]); hier kiest de herkenner uit
    private var gesproken: Map<String, String> = emptyMap()
    // Ook elk begin van een langere zin: is wat je tot nu toe zei een compleet commando dat nergens meer op doorgaat?
    private var voorvoegsels: Set<String> = emptySet()
    private var zinnenTijd = 0L

    val klaar: Boolean get() = model != null

    /** Het tussenresultaat is nu al een volledig commando: de assistent hoeft niet lang op stilte te wachten. */
    @Volatile var compleet = false
        private set

    /** Er is al een echt woord herkend (niet alleen ruis of het wekwoord zelf). */
    @Volatile var iets = false
        private set

    fun laad(map: File) = h.post {
        if (model != null) return@post
        runCatching {
            LibVosk.setLogLevel(LogLevel.WARNINGS)
            val m = Model(map.path)
            model = m
            maakVast()
            android.util.Log.i("Haard", "Vosk geladen")
        }.onFailure { android.util.Log.e("Haard", "Vosk laden mislukt", it) }
        ververs()
    }

    private fun maakVast() {
        val m = model ?: return
        if (zinnen.isEmpty()) return
        val kennis = HashMap<String, String?>()
        gesproken = zinnen.entries.mapNotNull { (z, o) ->
            val w = z.split(' ').map { kennis.getOrPut(it) { kenbaar(m, it) } ?: return@mapNotNull null }
            w.joinToString(" ") to o
        }.toMap()
        android.util.Log.i("Haard", "Gesplitst: ${kennis.filter { it.value != null && it.value != it.key }}, onbekend: ${kennis.filterValues { it == null }.keys}")
        vast?.close()
        vast = runCatching { Recognizer(m, 16000f, JSONArray(gesproken.keys.toList() + "[unk]").toString()).apply { setWords(true) } }.getOrNull()
        voorvoegsels = gesproken.keys.flatMap { z -> z.indices.filter { z[it] == ' ' }.map { z.substring(0, it) } }.toSet()
    }

    private interface VoskWoorden : com.sun.jna.Library {
        fun vosk_model_find_word(model: com.sun.jna.Pointer, word: String): Int
    }
    private val woorden: VoskWoorden by lazy { com.sun.jna.Native.load("vosk", VoskWoorden::class.java) }

    /**
     * Het woord zoals Vosk het kan horen: het woord zelf als het in de woordenlijst van het kleine model staat, anders
     * in twee bekende stukken geknipt ("kerstlampjes" → "kerst lampjes"), of null als dat ook niet kan.
     */
    private fun kenbaar(m: Model, w: String): String? {
        fun kent(x: String) = woorden.vosk_model_find_word(m.pointer, x) >= 0
        if (kent(w)) return w
        for (i in 3..w.length - 3) if (kent(w.substring(0, i)) && kent(w.substring(i))) return w.substring(0, i) + " " + w.substring(i)
        return null
    }

    /** Begin van een commando: schoon beginnen. */
    fun begin() = h.post { vast?.reset(); piek = 100f; compleet = false; iets = false }

    fun geluid(pcm: ByteArray) = h.post {
        val v = vast ?: return@post
        val luid = harder(pcm)
        v.acceptWaveForm(luid, luid.size)
        val deel = JSONObject(v.partialResult).optString("partial").replace("[unk]", "").trim()
        compleet = deel in gesproken && deel !in voorvoegsels
        iets = deel.isNotEmpty()
    }

    // De microfoon van de Fire is zacht (zacht praten ~70, normaal ~150-600): voor Vosk tot 25 keer harder. Het hardste stukje tot nu
    // toe bepaalt hoeveel, zodat luide spraak niet over de rand gaat (dan klinkt het vervormd en verstaat Vosk het niet).
    private var piek = 400f

    private fun harder(pcm: ByteArray): ByteArray {
        val n = pcm.size / 2
        var som = 0.0
        for (i in 0 until n) { val x = ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xff)).toShort().toDouble(); som += x * x }
        piek = maxOf(piek, Math.sqrt(som / n).toFloat())
        val keer = (2500f / piek).coerceIn(1f, 25f)
        if (keer <= 1f) return pcm
        val uit = ByteArray(pcm.size)
        for (i in 0 until n) {
            val x = ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xff)).toShort()
            val y = (x * keer).toInt().coerceIn(-32768, 32767)
            uit[2 * i] = y.toByte(); uit[2 * i + 1] = (y shr 8).toByte()
        }
        return uit
    }

    /** Klaar met praten: welk commando was het (of null), en was er überhaupt een woord? [dan] komt op de verstaan-draad. */
    fun einde(dan: (String?, Boolean) -> Unit) = h.post {
        compleet = false
        var woord = false
        val c = vast?.finalResult?.let { r ->
            val o = JSONObject(r)
            val zeker = o.optJSONArray("result")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).optDouble("conf", 0.0) } }.orEmpty()
            android.util.Log.i("Haard", "Vosk vast: \"${o.optString("text")}\" ${zeker.map { (it * 100).toInt() }}")
            woord = o.optString("text").replace("[unk]", "").isNotBlank()
            Zinnen.herken(o.optString("text"), zeker, gesproken)
        }
        dan(c, woord)
        // Af en toe de namen in Home Assistant opnieuw ophalen (een nieuwe lamp of kamer komt zo vanzelf mee)
        if (System.currentTimeMillis() - zinnenTijd > 30 * 60_000) ververs()
    }

    /** De namen van apparaten en kamers uit Home Assistant halen en de commando's opnieuw maken. */
    fun ververs() {
        zinnenTijd = System.currentTimeMillis()
        Thread {
            val z = runCatching { haalZinnen() }.getOrNull() ?: return@Thread
            h.post { if (z.isNotEmpty() && z != zinnen) { zinnen = z; maakVast(); android.util.Log.i("Haard", "${z.size} vaste zinnen, vast=${vast != null}") } }
        }.start()
    }

    private fun ws(type: String, extra: JSONObject = JSONObject()): JSONObject? {
        val klaar = CountDownLatch(1)
        var uit: JSONObject? = null
        HomeAssistant.Socket.stuur(extra.put("type", type)) { r -> uit = r.optJSONObject("result"); klaar.countDown() }
        klaar.await(15, TimeUnit.SECONDS)
        return uit
    }

    private fun wsLijst(type: String): JSONArray? {
        val klaar = CountDownLatch(1)
        var uit: JSONArray? = null
        HomeAssistant.Socket.stuur(JSONObject().put("type", type)) { r -> uit = r.optJSONArray("result"); klaar.countDown() }
        klaar.await(15, TimeUnit.SECONDS)
        return uit
    }

    private fun haalZinnen(): Map<String, String> {
        if (!HomeAssistant.ingelogd) return emptyMap()
        val lijst = ws("homeassistant/expose_entity/list")?.optJSONObject("exposed_entities") ?: return emptyMap()
        val ids = lijst.keys().asSequence().filter { lijst.optJSONObject(it)?.optBoolean("conversation") == true }.toSet()
        // De aliassen ("mijn lamp", "kerstlampjes") staan niet in config/entity_registry/list, wel in get_entries
        val aliassen = HashMap<String, List<String>>()
        ws("config/entity_registry/get_entries", JSONObject().put("entity_ids", JSONArray(ids.toList())))?.let { l ->
            for (id in l.keys()) {
                val a = l.optJSONObject(id)?.optJSONArray("aliases") ?: continue
                aliassen[id] = (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotEmpty() && s != "null" } }
            }
        }
        val (code, tekst) = HomeAssistant.vraag("GET", "/api/states", null)
        if (code != 200) return emptyMap()
        val staten = JSONArray(tekst)
        val apparaten = (0 until staten.length()).map { staten.getJSONObject(it) }.filter { it.optString("entity_id") in ids }.map {
            val id = it.optString("entity_id")
            val naam = it.optJSONObject("attributes")?.optString("friendly_name").orEmpty()
            Zinnen.Apparaat(listOf(naam) + aliassen[id].orEmpty(), id.substringBefore('.'))
        }
        val kamers = ArrayList<String>()
        wsLijst("config/area_registry/list")?.let { l ->
            for (i in 0 until l.length()) {
                val a = l.getJSONObject(i)
                kamers.add(a.optString("name"))
                a.optJSONArray("aliases")?.let { al -> for (j in 0 until al.length()) kamers.add(al.optString(j)) }
            }
        }
        return Zinnen.bouw(apparaten, kamers)
    }
}
