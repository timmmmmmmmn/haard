package nl.timvanbergen.haard

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import org.json.JSONObject

/**
 * Eén commando, zo snel mogelijk, zonder AI en zonder stem:
 *  1. luisteren: Vosk op de tablet mag alleen kiezen uit de vaste commando's van [Zinnen];
 *  2. zodra de zin compleet is en je stopt met praten, gaat hij naar Home Assistant;
 *  3. gelukt = een belletje, niet gelukt = een foutgeluid; de tekst staat even op het scherm.
 * Alles gebeurt op één eigen draad, zodat er nooit twee dingen tegelijk aan de toestand zitten.
 */
class Assistent(private val ctx: Context) {

    enum class Fase { RUST, LUISTEREN, DENKEN }

    companion object {
        /** Het geluidsniveau van de kamer zonder spraak; de microfoonlus houdt het bij (-1 = nog onbekend). */
        @Volatile var achtergrond = -1f
    }

    private val draad = HandlerThread("assistent").apply { start() }
    private val h = Handler(draad.looper)

    @Volatile var fase = Fase.RUST
        private set

    private var beurt = 0 // elke nieuwe vraag krijgt een nummer; late berichten van een oude vraag tellen niet
    private var gestopt = false

    // Zelf horen dat je klaar bent met praten: eerst duidelijk spraak, daarna stilte ten opzichte van het stilste
    // stukje (ook van vlak voor het wekwoord). Zonder duidelijke spraak doet Haard niets (spookcontrole).
    private var stilsteBlok = Float.MAX_VALUE
    private var spraakBlokken = 0
    private var hardste = 0f // voor het logboek: hoe hard was het hardste stukje
    private var stilteBlokken = 0

    /**
     * Wekwoord gehoord of op de microfoon getikt. [voorloop] = het geluid van vlak ervoor: wie "Hey Fire lamp uit"
     * in één adem zegt, is al begonnen voordat het wekwoord herkend is.
     */
    fun start(voorloop: List<ByteArray> = emptyList()) = h.post {
        begin()
        if (fase == Fase.LUISTEREN) voorloop.forEach { stuurGeluid(it) }
    }

    /** Weg met het commando (tik op het scherm). */
    fun stop() = h.post { klaar(null) }

    /** 80 ms geluid van de microfoon (16 kHz, 16 bit, mono); alleen nodig tijdens het luisteren. */
    fun geluid(pcm: ByteArray) {
        if (fase != Fase.LUISTEREN) return
        h.post { stuurGeluid(pcm) }
    }

    private fun begin() {
        if (!HomeAssistant.ingelogd) {
            Geluid.fout()
            status("fout", "Haard is nog niet verbonden met Home Assistant. Open de instellingen om in te loggen.")
            return
        }
        if (!Verstaan.klaar) {
            Geluid.fout()
            status("fout", "Haard haalt het spraakmodel nog op. Even geduld.")
            return
        }
        val mijn = ++beurt
        fase = Fase.LUISTEREN
        gestopt = false
        stilsteBlok = achtergrond.takeIf { it >= 0 }?.coerceAtLeast(30f) ?: Float.MAX_VALUE; spraakBlokken = 0; stilteBlokken = 0; hardste = 0f
        Geluid.luister()
        status("luisteren")
        Verstaan.begin()
        // Niemand zegt iets: na 5 s stoppen. Een commando duurt nooit langer dan 8 s.
        h.postDelayed({ if (mijn == beurt && fase == Fase.LUISTEREN && !Verstaan.iets) eindeGeluid() }, 5_000)
        h.postDelayed({ if (mijn == beurt && fase == Fase.LUISTEREN) eindeGeluid() }, 8_000)
    }

    private fun stuurGeluid(pcm: ByteArray) {
        if (fase != Fase.LUISTEREN || gestopt) return
        Verstaan.geluid(pcm)
        eigenEinde(pcm)
    }

    /** Hoeveel blokken van 80 ms duidelijke spraak er minstens moeten zijn; 's nachts strenger. */
    private fun minSpraak() = if (Stilte.nu) 4 else 3

    private fun eigenEinde(pcm: ByteArray) {
        var som = 0.0
        val n = pcm.size / 2
        for (i in 0 until n) { val s = ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xff)).toShort().toDouble(); som += s * s }
        val rms = Math.sqrt(som / n).toFloat()
        stilsteBlok = minOf(stilsteBlok, rms)
        hardste = maxOf(hardste, rms)
        // Vooral ten opzichte van de stilte in de kamer: de microfoon van de Fire is zacht (zacht gezegd "lamp uit"
        // haalt maar ~200, in een stille kamer is het ~5). Tegen spookcommando's waakt vooral Vosk (zeker van een commando).
        if (rms > maxOf(stilsteBlok * 3f, 50f)) { spraakBlokken++; stilteBlokken = 0 }
        else if (rms < maxOf(stilsteBlok * 2f, 35f)) stilteBlokken++
        else stilteBlokken = 0
        // Minstens ~0,25 s gepraat; is de zin al een compleet commando, dan na 0,16 s stilte klaar, anders na 0,32 s
        // Pas stoppen als er een echt woord gehoord is: de stilte na "Hey Fire" (uit de voorloop) telt niet
        if (spraakBlokken >= minSpraak() && ((stilteBlokken >= 4 && Verstaan.iets) || (stilteBlokken >= 2 && Verstaan.compleet))) eindeGeluid()
    }

    private fun eindeGeluid() {
        if (gestopt) return
        gestopt = true
        fase = Fase.DENKEN
        status("denken", stap = "verstaan")
        val mijn = beurt
        val spraak = spraakBlokken >= minSpraak()
        Verstaan.einde { commando, woord -> h.post { if (mijn == beurt) naVerstaan(commando, spraak && woord) } }
    }

    private fun naVerstaan(commando: String?, spraak: Boolean) {
        android.util.Log.i("Haard", "Verstaan: commando=$commando spraak=$spraak " +
            "(blokken=$spraakBlokken, hardste=${hardste.toInt()}, stilste=${stilsteBlok.toInt()}, kamer=${achtergrond.toInt()})")
        // Een commando alleen bij duidelijke spraak (nooit een lamp door ruis); geen spraak = stil weer weg
        if (!spraak) return klaar(null)
        if (commando == null) {
            // 's Nachts geen foutgeluid en niets op het scherm
            if (Stilte.nu) return klaar(null)
            Geluid.fout()
            return klaar("Dat commando ken ik niet.")
        }
        if (!HomeAssistant.Socket.klaar) return mislukt("Geen verbinding met Home Assistant.")
        status("denken", jij = commando, stap = "uitvoeren")
        vraagHA(commando)
    }

    /** De eigen afhandeling van Home Assistant (geen AI), met het apparaat erbij: dan weet HA in welke kamer je bent. */
    private fun vraagHA(tekst: String) {
        val mijn = beurt
        var gehoord = false
        val msg = JSONObject().put("type", "conversation/process").put("text", tekst)
            .put("language", "nl").put("agent_id", "conversation.home_assistant")
        Esphome.apparaat?.let { msg.put("device_id", it) }
        HomeAssistant.Socket.stuur(msg) { r -> h.post {
            if (mijn != beurt || gehoord) return@post
            gehoord = true
            if (!r.optBoolean("success", false)) return@post mislukt(
                if (r.optJSONObject("error")?.optString("code") == "verbinding") "Geen verbinding met Home Assistant." else null)
            val resp = r.optJSONObject("result")?.optJSONObject("response") ?: return@post mislukt(null)
            val zin = Opdrachten.vertaalStaat(resp.optJSONObject("speech")?.optJSONObject("plain")?.optString("speech").orEmpty())
            android.util.Log.i("Haard", "Home Assistant: ${resp.optString("response_type")} \"$zin\"")
            if (resp.optString("response_type") == "action_done") {
                Geluid.klaar()
                klaar(zin.ifEmpty { "Gedaan" }, tekst)
            } else {
                Geluid.fout()
                klaar(zin.ifEmpty { "Dat lukte niet." }, tekst)
            }
        } }
        h.postDelayed({ if (mijn == beurt && !gehoord) { gehoord = true; mislukt("Home Assistant antwoordt niet.") } }, 5_000)
    }

    private fun mislukt(melding: String?) {
        Geluid.fout()
        klaar(melding ?: "Er ging iets mis.")
    }

    private fun klaar(antwoordTekst: String?, jij: String? = null) {
        val was = fase
        fase = Fase.RUST
        beurt++ // late berichten van dit commando tellen niet meer
        if (antwoordTekst == null && jij == null) status("weg")
        else if (was != Fase.RUST || antwoordTekst != null) status("klaar", jij = jij, antwoord = antwoordTekst)
        if (antwoordTekst != null) android.util.Log.i("Haard", "Klaar: \"${jij.orEmpty()}\" → \"$antwoordTekst\"")
    }

    private fun status(fase: String, tekst: String? = null, jij: String? = null, antwoord: String? = null, stap: String? = null) {
        val o = JSONObject().put("fase", fase)
        stap?.let { o.put("stap", it) }
        jij?.let { o.put("jij", it) }
        (antwoord ?: tekst)?.let { o.put("antwoord", it) }
        Bus.stuur("assist", o)
    }
}

/** Wat Home Assistant terugzegt, in gewoon Nederlands. */
object Opdrachten {

    /** Home Assistant zegt soms de Engelse toestand ("Nee, die is off"): naar gewoon Nederlands. */
    fun vertaalStaat(zin: String): String {
        val woorden = mapOf("off" to "uit", "on" to "aan", "unavailable" to "niet bereikbaar", "unknown" to "onbekend",
            "closed" to "dicht", "not_home" to "niet thuis", "home" to "thuis", "playing" to "aan het spelen", "paused" to "gepauzeerd",
            "idle" to "niet actief", "standby" to "stand-by", "heat" to "verwarmen", "cool" to "koelen", "locked" to "op slot", "unlocked" to "open")
        return Regex("\\b(not_home|unavailable|unknown|closed|playing|paused|standby|unlocked|locked|idle|heat|cool|home|off|on)\\b")
            .replace(zin) { woorden[it.value] ?: it.value }
    }
}
