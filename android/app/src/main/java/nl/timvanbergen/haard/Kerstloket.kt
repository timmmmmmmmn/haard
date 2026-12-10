package nl.timvanbergen.haard

import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket

/**
 * Het loket voor de Kerstboom-app op de telefoon: een heel klein HTTP-servertje in het eigen netwerk (net als de
 * ESPHome-API zonder wachtwoord). De app vindt Haard via mDNS (_esphomelib._tcp) en praat dan met deze poort.
 *
 * - GET  /kerst        → {"aantal": …, "aan": …, "tekening": …, "leds": "rrggbb…"}
 * - PUT  /kerst/leds   → lichaam = drie bytes per lampje; de lampjes nemen het meteen over
 * - GET/PUT /kerst/model → het 3D-model uit de scan van de app (JSON), zodat een andere telefoon het ook heeft
 * - POST /kerst/stand   → JSON met wat er verandert: aan, helderheid (0..1), kleur ("rrggbb"), effect (zoals in Home
 *                          Assistant), snelheid, omgekeerd, kleur1, kleur2, stijl
 * - POST /kerst/timer   → {"aan": "17:00", "uit": "23:30"} (leeg = geen)
 * - POST /kerst/vrijgeven → vijf minuten loslaten voor de iDeal LED-app
 */
object Kerstloket {

    const val POORT = 6055
    private const val TAG = "Kerstloket"
    private var gestart = false

    fun start() {
        if (gestart) return
        gestart = true
        Thread({
            val server = runCatching { ServerSocket(POORT) }.onFailure { Log.w(TAG, "poort $POORT", it) }.getOrNull() ?: return@Thread
            while (true) {
                val s = runCatching { server.accept() }.getOrNull() ?: continue
                Thread({ verbinding(s) }, "kerstloket").start()
            }
        }, "kerstloket").start()
    }

    private fun verbinding(s: Socket) {
        s.tcpNoDelay = true
        val inp = BufferedInputStream(s.getInputStream())
        val o = s.getOutputStream()
        try {
            // Blijft open zolang de app wil (keep-alive): tijdens het vegen komt er elke paar tientallen ms een tekening
            while (true) {
                val regel = regel(inp) ?: return
                val (methode, pad) = regel.split(" ").let { (it.getOrNull(0) ?: "") to (it.getOrNull(1) ?: "") }
                var lengte = 0
                while (true) {
                    val kop = regel(inp) ?: return
                    if (kop.isEmpty()) break
                    if (kop.startsWith("content-length:", ignoreCase = true)) lengte = kop.substringAfter(':').trim().toInt()
                }
                if (lengte > 65_536) return
                val lichaam = ByteArray(lengte)
                var gelezen = 0
                while (gelezen < lengte) {
                    val r = inp.read(lichaam, gelezen, lengte - gelezen)
                    if (r < 0) return
                    gelezen += r
                }
                behandel(o, methode, pad, lichaam)
            }
        } catch (_: Exception) {
        } finally {
            runCatching { s.close() }
        }
    }

    private fun behandel(o: OutputStream, methode: String, pad: String, lichaam: ByteArray) {
        when {
            methode == "GET" && pad == "/kerst" -> antwoord(o, 200, toestand())
            methode == "POST" && pad == "/kerst/stand" -> {
                val j = JSONObject(lichaam.decodeToString())
                val hex = { k: String -> j.optString(k).takeIf { it.length == 6 }?.toIntOrNull(16) }
                Kerstlampjes.stel(
                    j.optInt("snelheid", -1).takeIf { it > 0 }, if (j.has("omgekeerd")) j.getBoolean("omgekeerd") else null,
                    hex("kleur1"), hex("kleur2"), j.optInt("stijl", -1).takeIf { it >= 0 })
                // Andere instellingen van het lopende effect: dat effect opnieuw sturen
                val instelling = listOf("snelheid", "omgekeerd", "kleur1", "kleur2", "stijl").any { j.has(it) }
                val effect = j.optString("effect").ifEmpty { null } ?: if (instelling) Kerstlampjes.effect else null
                val kleur = hex("kleur")?.let { k -> floatArrayOf((k shr 16 and 0xff) / 255f, (k shr 8 and 0xff) / 255f, (k and 0xff) / 255f) }
                Kerstlampjes.zet(
                    if (j.has("aan")) j.getBoolean("aan") else null,
                    if (j.has("helderheid")) j.getDouble("helderheid").toFloat() else null,
                    kleur, effect)
                Esphome.meldKerst()
                antwoord(o, 200, toestand())
            }
            methode == "POST" && pad == "/kerst/timer" -> {
                val j = JSONObject(lichaam.decodeToString())
                Kerstlampjes.zetTimer(if (j.has("aan")) j.getString("aan") else null, if (j.has("uit")) j.getString("uit") else null)
                antwoord(o, 200, toestand())
            }
            methode == "POST" && pad == "/kerst/vrijgeven" -> {
                Kerstlampjes.vrijgeven()
                antwoord(o, 204, null)
            }
            methode == "PUT" && pad == "/kerst/leds" && lichaam.size % 3 == 0 -> {
                val was = Kerstlampjes.aan && Kerstlampjes.tekening && !Kerstlampjes.muziek
                Kerstlampjes.teken(lichaam)
                if (!was) Esphome.meldKerst()
                antwoord(o, 204, null)
            }
            methode == "GET" && pad == "/kerst/model" -> antwoord(o, 200, Instellingen.prefs.getString("kerst_model", "") ?: "")
            methode == "PUT" && pad == "/kerst/model" -> {
                Instellingen.prefs.edit().putString("kerst_model", lichaam.decodeToString()).apply()
                antwoord(o, 204, null)
            }
            else -> antwoord(o, 404, null)
        }
    }

    private fun toestand(): String {
        val k = Kerstlampjes.kleur
        val hex = { v: Int -> "%06x".format(v and 0xFFFFFF) }
        return JSONObject()
            .put("aantal", Kerstlampjes.aantal)
            .put("aan", Kerstlampjes.aan)
            .put("helderheid", Kerstlampjes.helderheid.toDouble())
            .put("kleur", hex((Math.round(k[0] * 255) shl 16) or (Math.round(k[1] * 255) shl 8) or Math.round(k[2] * 255)))
            .put("effect", Kerstlampjes.effect ?: "")
            .put("tekening", Kerstlampjes.tekening)
            .put("snelheid", Kerstlampjes.snelheid)
            .put("omgekeerd", Kerstlampjes.omgekeerd)
            .put("kleur1", hex(Kerstlampjes.patroonKleuren[0]))
            .put("kleur2", hex(Kerstlampjes.patroonKleuren[1]))
            .put("stijl", Kerstlampjes.muziekstijl)
            .put("timerAan", Kerstlampjes.timerAan)
            .put("timerUit", Kerstlampjes.timerUit)
            .put("leds", Kerstlampjes.leds.joinToString("") { "%02x".format(it) })
            .toString()
    }

    private fun antwoord(o: OutputStream, code: Int, json: String?) {
        val data = json?.toByteArray() ?: ByteArray(0)
        val status = when (code) { 200 -> "OK"; 204 -> "No Content"; else -> "Not Found" }
        val kop = "HTTP/1.1 $code $status\r\nContent-Length: ${data.size}\r\n" +
            (if (json != null) "Content-Type: application/json\r\n" else "") + "Connection: keep-alive\r\n\r\n"
        o.write(kop.toByteArray() + data)
        o.flush()
    }

    private fun regel(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = i.read()
            if (c < 0) return null
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 2000) return null
        }
    }
}
