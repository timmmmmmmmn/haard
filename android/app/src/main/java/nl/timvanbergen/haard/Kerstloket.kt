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
            methode == "GET" && pad == "/kerst" -> antwoord(o, 200, JSONObject()
                .put("aantal", Kerstlampjes.aantal)
                .put("aan", Kerstlampjes.aan)
                .put("tekening", Kerstlampjes.tekening)
                .put("leds", Kerstlampjes.leds.joinToString("") { "%02x".format(it) })
                .toString())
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
