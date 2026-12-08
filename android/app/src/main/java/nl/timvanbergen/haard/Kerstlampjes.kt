package nl.timvanbergen.haard

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * De kerstlampjes van AliExpress (iDeal LED, Bluetooth-naam ISP-…/IDL-…/ULK-…) als lamp van Haard in Home
 * Assistant. Home Assistant heeft zelf geen Bluetooth in de buurt; de Fire staat in dezelfde kamer en praat
 * met de controller. Protocol naar github.com/8none1/idealLED: 16 bytes, AES-128-ECB met een vaste sleutel,
 * command set TYPE2 (firmware TR2309R012-01, advertentietype 0x10).
 *
 * De lampjes kunnen hun toestand niet melden: Haard onthoudt wat hij het laatst stuurde. Aan en uit sturen alleen
 * aan of uit, zodat het patroon dat in de iDeal LED-app gemaakt is blijft staan; alleen als je in Home Assistant
 * zelf een kleur of helderheid kiest, gaat er een kleur naar de lampjes (en is het patroon weg).
 * De verbinding blijft altijd open (anders reageren ze pas na een paar seconden): valt hij weg, dan verbindt Haard
 * vanzelf opnieuw. Zolang Haard verbonden is, kan de iDeal LED-app er niet bij: daarvoor is [vrijgeven].
 */
@SuppressLint("MissingPermission")
object Kerstlampjes {

    private const val TAG = "Kerstlampjes"
    private val NAMEN = listOf("ISP-", "IDL-", "ULK-")
    private val DIENST = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
    private val OPDRACHT = UUID.fromString("d44bc439-abfd-45a2-b575-925416129600")
    private val SLEUTEL = byteArrayOf(0x34, 0x52, 0x2A, 0x5B, 0x7A, 0x6E, 0x49, 0x2C, 0x08, 0x09, 0x0A, 0x9D.toByte(),
        0x8D.toByte(), 0x2A, 0x23, 0xF8.toByte())
    private const val OPNIEUW = 30_000L
    private const val VRIJ = 5 * 60_000L
    const val MUZIEK = "🎵 Muziek"

    private lateinit var ctx: Context
    private val werk = Executors.newSingleThreadScheduledExecutor()
    private var gatt: BluetoothGatt? = null
    private var kanaal: BluetoothGattCharacteristic? = null
    private var opnieuw: java.util.concurrent.ScheduledFuture<*>? = null
    @Volatile private var vrijTot = 0L
    // Gebeurtenissen uit de Bluetooth-callbacks: "verbonden", "diensten", "geschreven", "weg"
    private val gebeurt = LinkedBlockingQueue<String>()

    // Laatst gestuurde toestand (helderheid en kleur 0..1), bewaard over herstarts
    val aan get() = Instellingen.prefs.getBoolean("kerst_aan", false)
    /** Muziekmodus: de microfoon in de controller, stijl 4 uit de app (alles uit, licht op bij geluid). */
    val muziek get() = Instellingen.prefs.getBoolean("kerst_muziek", false)
    val helderheid get() = Instellingen.prefs.getFloat("kerst_helderheid", 1f)
    val kleur get() = floatArrayOf(
        Instellingen.prefs.getFloat("kerst_r", 1f), Instellingen.prefs.getFloat("kerst_g", 0.55f), Instellingen.prefs.getFloat("kerst_b", 0.15f))

    fun start(c: Context) {
        ctx = c.applicationContext
        werk.execute { houVerbonden() }
    }

    /**
     * Verbinden als dat nog niet zo is; lukt het niet (lampjes uit, of de iDeal LED-app houdt ze vast), dan over een
     * halve minuut weer. Na het verbinden meteen de toestand uit Home Assistant sturen: zo gebeurt een opdracht die
     * intussen niet aankwam alsnog.
     */
    private fun houVerbonden() {
        opnieuw?.cancel(false)
        if (kanaal != null) return
        val wacht = vrijTot - SystemClock.elapsedRealtime()
        if (wacht > 0) { opnieuw = werk.schedule({ houVerbonden() }, wacht, TimeUnit.MILLISECONDS); return }
        if (runCatching { verbind() }.onFailure { Log.w(TAG, "verbinden", it) }.getOrNull() == null) {
            sluit()
            opnieuw = werk.schedule({ houVerbonden() }, OPNIEUW, TimeUnit.MILLISECONDS)
            return
        }
        Log.i(TAG, "verbonden, toestand: ${if (aan) "aan" else "uit"}")
        val pakketten = when { !aan -> listOf(UIT); muziek -> listOf(AAN, MUZIEK_AAN); else -> listOf(AAN) }
        if (!runCatching { stuur(pakketten) }.getOrDefault(false)) {
            sluit()
            opnieuw = werk.schedule({ houVerbonden() }, 5_000, TimeUnit.MILLISECONDS)
        }
    }

    /** Knop in Home Assistant: vijf minuten loslaten, zodat de iDeal LED-app erbij kan (een patroon instellen). */
    fun vrijgeven() = werk.execute {
        vrijTot = SystemClock.elapsedRealtime() + VRIJ
        sluit()
        Log.i(TAG, "vrijgegeven voor de app")
        houVerbonden()
    }

    /**
     * Opdracht uit Home Assistant; null = laten zoals het was. [nieuwEffect] is [MUZIEK] of "None". Uitzetten of een
     * kleur kiezen stopt de muziekmodus ook. Het versturen gebeurt op de achtergrond.
     */
    fun zet(nieuwAan: Boolean?, nieuweHelderheid: Float?, nieuweKleur: FloatArray?, nieuwEffect: String? = null) {
        val kleur = nieuweHelderheid != null || nieuweKleur != null
        val wasMuziek = muziek
        val wilMuziek = nieuwAan != false && when {
            nieuwEffect != null -> nieuwEffect == MUZIEK
            kleur -> false
            else -> wasMuziek
        }
        Instellingen.prefs.edit().apply {
            nieuwAan?.let { putBoolean("kerst_aan", it) }
            nieuweHelderheid?.let { putFloat("kerst_helderheid", it.coerceIn(0f, 1f)) }
            nieuweKleur?.let { putFloat("kerst_r", it[0]); putFloat("kerst_g", it[1]); putFloat("kerst_b", it[2]) }
            putBoolean("kerst_muziek", wilMuziek && aan)
        }.apply()
        val pakketten = when {
            !aan -> (if (wasMuziek) MUZIEK_UIT else emptyList()) + UIT
            wilMuziek -> listOf(AAN, MUZIEK_AAN)
            // Uit de muziekmodus: zo komt het patroon uit de app terug (zelf uitgeprobeerd)
            wasMuziek -> MUZIEK_UIT + UIT + AAN + (if (kleur) listOf(kleurPakket()) else emptyList())
            kleur -> listOf(AAN, kleurPakket())
            else -> listOf(AAN)
        }
        werk.execute {
            // Een opdracht uit Home Assistant gaat voor: dan niet langer vrijgeven
            vrijTot = 0L
            // Eén keer opnieuw proberen met een verse verbinding (de controller laat soms los)
            for (poging in 1..2) {
                if (runCatching { stuur(pakketten) }.onFailure { Log.w(TAG, "poging $poging", it) }.getOrDefault(false)) return@execute
                sluit()
            }
            houVerbonden()
        }
    }

    // "TURN", "MIC" en "RSTOPR" zoals de iDeal LED-app ze stuurt (github.com/HanagataGH/idealled, LightStripBleSendData)
    private val AAN = pakket(0x05, 0x54, 0x55, 0x52, 0x4E, 0x01)
    private val UIT = pakket(0x05, 0x54, 0x55, 0x52, 0x4E, 0x00)
    // MIC 1, gevoeligheid 100 %, stijl 3 (de vierde in de lijst van de app)
    private val MUZIEK_AAN = pakket(0x06, 0x4D, 0x49, 0x43, 0x01, 100, 3)
    private val MUZIEK_UIT = listOf(pakket(0x04, 0x4D, 0x49, 0x43, 0x00), pakket(0x06, 0x52, 0x53, 0x54, 0x4F, 0x50, 0x52))

    private fun kleurPakket(): ByteArray {
        // De controller wil 5 bits per kleur (0..31): volle 8 bits kan, maar trekt te veel stroom
        val p = pakket(0x0F, 0x53, 0x47, 0x4C, 0x53, 0x00, 0x00, 0x64, 0x50, 0x1F, 0x00, 0x00, 0x1F, 0x00, 0x00, 0x32)
        val k = kleur
        for (i in 0..2) p[9 + i] = ((Math.round(k[i] * helderheid * 255) shr 3).coerceIn(0, 31)).toByte()
        return p
    }

    private fun pakket(vararg b: Int) = ByteArray(16).also { p -> b.forEachIndexed { i, v -> p[i] = v.toByte() } }

    private fun versleutel(p: ByteArray): ByteArray =
        Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(SLEUTEL, "AES")) }.doFinal(p)

    // ---------- Bluetooth (alleen op de werkthread) ----------

    private fun stuur(pakketten: List<ByteArray>): Boolean {
        val k = kanaal ?: verbind() ?: return false
        val g = gatt ?: return false
        for (p in pakketten) {
            gebeurt.clear()
            k.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            k.value = versleutel(p)
            if (!g.writeCharacteristic(k)) return false
            if (wacht("geschreven", 3_000) == null) return false
            // Een reeks (uit de muziekmodus) heeft tijd nodig tussen de stappen
            if (pakketten.size > 2) SystemClock.sleep(400)
        }
        return true
    }

    private fun verbind(): BluetoothGattCharacteristic? {
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return null
        if (!adapter.isEnabled) {
            @Suppress("DEPRECATION") adapter.enable()
            repeat(50) { if (!adapter.isEnabled) SystemClock.sleep(200) }
            if (!adapter.isEnabled) return null
        }
        val apparaat = Instellingen.prefs.getString("kerst_adres", null)?.let { adapter.getRemoteDevice(it) }
            ?: zoek(adapter) ?: return null
        gebeurt.clear()
        val g = apparaat.connectGatt(ctx, false, terug, BluetoothDevice.TRANSPORT_LE)
        gatt = g
        if (wacht("verbonden", 15_000) == null) {
            // Misschien een ander adres gekregen: de volgende keer opnieuw zoeken
            Instellingen.prefs.edit().remove("kerst_adres").apply()
            return null
        }
        g.discoverServices()
        if (wacht("diensten", 10_000) == null) return null
        val k = g.getService(DIENST)?.getCharacteristic(OPDRACHT) ?: return null
        // De controller heeft na het verbinden even nodig, anders mist hij de eerste opdracht
        SystemClock.sleep(1_500)
        kanaal = k
        return k
    }

    /** Zoekt de controller op naam (sterkste signaal) en onthoudt zijn adres. */
    private fun zoek(adapter: BluetoothAdapter): BluetoothDevice? {
        val scanner = adapter.bluetoothLeScanner ?: return null
        val gevonden = HashMap<String, ScanResult>()
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                val naam = r.scanRecord?.deviceName ?: r.device.name ?: return
                if (NAMEN.any { naam.startsWith(it) }) synchronized(gevonden) { gevonden[r.device.address] = r }
            }
        }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb)
        SystemClock.sleep(8_000)
        runCatching { scanner.stopScan(cb) }
        val beste = synchronized(gevonden) { gevonden.values.maxByOrNull { it.rssi } } ?: return null
        Log.i(TAG, "gevonden: ${beste.scanRecord?.deviceName} ${beste.device.address} ${beste.rssi} dBm")
        Instellingen.prefs.edit().putString("kerst_adres", beste.device.address).apply()
        return beste.device
    }

    private fun wacht(wat: String, ms: Long): String? {
        val tot = SystemClock.elapsedRealtime() + ms
        while (true) {
            val e = gebeurt.poll(tot - SystemClock.elapsedRealtime(), TimeUnit.MILLISECONDS) ?: return null
            if (e == wat) return e
            if (e == "weg") return null
        }
    }

    private fun sluit() {
        gatt?.let { runCatching { it.disconnect(); it.close() } }
        gatt = null
        kanaal = null
    }

    private val terug = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, staat: Int) {
            if (staat == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) gebeurt.offer("verbonden")
            else {
                gebeurt.offer("weg")
                // Losgelaten door de controller (stroom eraf, of een app die het overnam): straks opnieuw verbinden
                werk.execute {
                    if (gatt !== g) return@execute
                    sluit()
                    opnieuw?.cancel(false)
                    opnieuw = werk.schedule({ houVerbonden() }, 5_000, TimeUnit.MILLISECONDS)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) gebeurt.offer("diensten") else gebeurt.offer("weg")
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) gebeurt.offer("geschreven") else gebeurt.offer("weg")
        }
    }
}
