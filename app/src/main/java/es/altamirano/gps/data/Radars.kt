package es.altamirano.gps.data

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import es.altamirano.gps.core.Radar
import es.altamirano.gps.core.RadarKind
import es.altamirano.gps.core.RadarList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Cómo avisar de un radar. */
enum class RadarAlertMode(val label: String) {
    /** Un pitido suave («bip-bip»), por el coche si va con Android Auto. */
    SOUND("Con pitido"),
    /** Sólo la franja roja en el mapa y en el coche. */
    SILENT("Sólo en pantalla"),
}

/** Lo que se puede elegir de los avisos de radares (en el móvil y en el coche). */
data class RadarSettings(
    val enabled: Boolean = true,
    val distanceM: Int = 500,
    val mode: RadarAlertMode = RadarAlertMode.SOUND,
    val kinds: Set<RadarKind> = setOf(RadarKind.FIXED, RadarKind.SECTION, RadarKind.MOBILE, RadarKind.RED_LIGHT),
) {
    companion object {
        val DISTANCES = listOf(300, 500, 800, 1000)
    }
}

/**
 * Los radares para avisar en coche. La app lleva una copia (`assets/radares.csv`, sacada del
 * GeoJSON de Radares Anunciados) para ir sin red desde el primer día. Con red y «Usar la red», una
 * vez al día se baja ese GeoJSON (DGT, Cataluña, Euskadi, ayuntamientos y OpenStreetMap; ~2,6 MB) y,
 * si falla, la lista oficial de la DGT; se guarda en `files/radares.csv`. Avisar de radares con su
 * ubicación es legal en España (los detectores no).
 */
object Radars {
    private const val URL_FEED = "https://geiserx.github.io/radares-anunciados-ha/feed.geojson"
    private const val URL_DGT = "https://nap.dgt.es/datex2/dgt/PredefinedLocationsPublication/radares/content.xml"
    private const val REFRESH_MS = 24L * 3600 * 1000
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var cached: List<Radar>? = null

    /**
     * La lista bajada. La que guardaba la 0.10.0 (sólo la DGT, líneas «F;»/«T;») se tira al actualizar:
     * la de la app ya trae más radares, y con red se baja la buena en el acto.
     */
    private fun file(context: Context) = File(context.filesDir, "radares.csv").also { f ->
        // Ojo: la de ahora empieza por el nombre de la clase («FIXED;…»): mirar «F;»/«T;» enteros. Hasta
        // la 0.20.0 se miraba sólo la letra y la lista bajada se borraba al leerla (se usaba la de la app).
        if (f.exists() && RadarList.isLegacyCsv(runCatching { f.bufferedReader().use { r -> String(CharArray(2).also { r.read(it) }) } }.getOrNull())) f.delete()
    }
    private fun prefs(context: Context) = context.getSharedPreferences("gps", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow<RadarSettings?>(null)
    /** Los ajustes, para que el móvil y el coche vean el mismo valor al cambiarlo en cualquiera. */
    fun settingsFlow(context: Context): StateFlow<RadarSettings?> { if (_settings.value == null) _settings.value = settings(context); return _settings.asStateFlow() }

    fun settings(context: Context): RadarSettings {
        val p = prefs(context)
        var kinds = p.getStringSet("radar_kinds", null)?.mapNotNull { runCatching { RadarKind.valueOf(it) }.getOrNull() }?.toSet()
        // Las cámaras de semáforo llegaron después (0.17.0): a quien ya había elegido clases, se le añaden una vez.
        if (kinds != null && !p.getBoolean("radar_kinds_red_light", false)) {
            kinds = kinds + RadarKind.RED_LIGHT
            p.edit { putStringSet("radar_kinds", kinds.map { it.name }.toSet()); putBoolean("radar_kinds_red_light", true) }
        }
        return RadarSettings(
            enabled = p.getBoolean("radar_alerts", true),
            distanceM = p.getInt("radar_distance", 500),
            mode = runCatching { RadarAlertMode.valueOf(p.getString("radar_mode", null) ?: "") }.getOrDefault(RadarAlertMode.SOUND),
            kinds = kinds ?: RadarSettings().kinds,
        )
    }

    fun save(context: Context, s: RadarSettings) {
        prefs(context).edit {
            putBoolean("radar_alerts", s.enabled)
            putInt("radar_distance", s.distanceM)
            putString("radar_mode", s.mode.name)
            putStringSet("radar_kinds", s.kinds.map { it.name }.toSet())
        }
        _settings.value = s
    }

    /** La lista: la última bajada o, si no hay, la que trae la app; más las cámaras de semáforo. */
    fun list(context: Context): List<Radar> = cached ?: load(context)

    /** Lee y parsea las dos listas (miles de líneas). Con cerrojo: quien llegue a la vez espera, no lo repite. */
    @Synchronized private fun load(context: Context): List<Radar> {
        cached?.let { return it }
        fun load(f: File, asset: String) = ((if (f.exists()) runCatching { f.readText() }.getOrNull() else null)
            ?: context.assets.open(asset).use { it.readBytes().decodeToString() }).let { RadarList.fromCsv(it) }
        return (load(file(context), "radares.csv") + load(redLightFile(context), "semaforos.csv")).also { cached = it }
    }

    /**
     * Deja la lista leída de antemano, fuera del hilo de la pantalla. El mapa y el servicio de
     * seguir la piden desde el hilo principal, y la primera vez (o tras bajar una nueva) leer los
     * ficheros ahí daba un tirón.
     */
    fun warm(context: Context) { val app = context.applicationContext; io.launch { runCatching { list(app) } } }

    /** Las cámaras de semáforo van aparte: ni la DGT ni Radares Anunciados las tienen; salen de OpenStreetMap. */
    private fun redLightFile(context: Context) = File(context.filesDir, "semaforos.csv")
    private const val OVERPASS = "https://overpass-api.de/api/interpreter"
    private const val RED_LIGHT_QUERY = "[out:json][timeout:180];area[\"ISO3166-1\"=\"ES\"][admin_level=2]->.es;" +
        "(relation[\"type\"=\"enforcement\"][\"enforcement\"=\"traffic_signals\"](area.es);" +
        "node[\"enforcement\"=\"traffic_signals\"](area.es););out body;>;out skel qt;"
    private const val RED_LIGHT_REFRESH_MS = 7L * 24 * 3600 * 1000

    /** Fecha de la lista que se usa (la bajada) o null si es la que trae la app. */
    fun updatedAt(context: Context): Long? = file(context).takeIf { it.exists() }?.lastModified()

    /** Fecha de la lista de cámaras de semáforo bajada, o null si es la que trae la app. */
    fun redLightsUpdatedAt(context: Context): Long? = redLightFile(context).takeIf { it.exists() }?.lastModified()

    /** Si toca bajar la lista de radares (más de un día) o la de semáforos (más de una semana). */
    fun radarsOld(context: Context): Boolean {
        // La fecha del fichero es la del servidor: se cuenta desde la última vez que se bajó.
        val fetched = prefs(context).getLong("radars_fetched", 0L).takeIf { it > 0 } ?: updatedAt(context) ?: return true
        return System.currentTimeMillis() - fetched >= REFRESH_MS
    }
    fun redLightsOld(context: Context) = redLightsUpdatedAt(context)?.let { System.currentTimeMillis() - it >= RED_LIGHT_REFRESH_MS } ?: true

    /** La fecha de la lista de Radares Anunciados en el servidor (`Last-Modified` de GitHub Pages), o null. */
    fun remoteModified(): Long? = runCatching {
        val c = URL(URL_FEED).openConnection() as HttpURLConnection
        c.requestMethod = "HEAD"; c.connectTimeout = 10_000; c.readTimeout = 10_000
        try { if (c.responseCode == 200) c.lastModified.takeIf { it > 0 } else null } finally { c.disconnect() }
    }.getOrNull()

    /** Si hace más de un día (o nunca), bajar las listas. Sólo con red y «Usar la red». */
    fun refreshIfOld(context: Context) {
        if (!Tiles.canUseNetwork(context)) return
        io.launch {
            if (redLightsOld(context)) updateRedLights(context)
            if (radarsOld(context)) updateRadars(context)
        }
    }

    /**
     * Baja la lista de radares: el GeoJSON de Radares Anunciados y, si falla, la de la DGT. Se queda
     * con la fecha del servidor (para saber luego si hay otra más nueva) o, con la DGT, con la de ahora.
     * Devuelve null si va bien o el motivo si no.
     */
    suspend fun updateRadars(context: Context): String? = withContext(Dispatchers.IO) {
        val f = file(context)
        var date = 0L
        val list = runCatching {
            val c = URL(URL_FEED).openConnection() as HttpURLConnection
            c.connectTimeout = 15_000; c.readTimeout = 60_000
            try {
                if (c.responseCode == 200) { date = c.lastModified; RadarList.parseFeed(c.inputStream.use { it.readBytes().decodeToString() }) } else null
            } finally { c.disconnect() }
        }.onFailure { Log.w("GpsDroid", "Radares (feed): ${it.message}") }.getOrNull()
            ?.takeIf { it.size >= 500 }
            ?: runCatching { date = 0L; get(URL_DGT)?.let { RadarList.parseDatex(it) } }.onFailure { Log.w("GpsDroid", "Radares (DGT): ${it.message}") }.getOrNull()
                ?.takeIf { it.size >= 100 }
            ?: return@withContext "No se ha podido bajar la lista de radares"
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(RadarList.toCsv(list))
        if (date > 0) tmp.setLastModified(date)
        tmp.renameTo(f)
        prefs(context).edit { putLong("radars_fetched", System.currentTimeMillis()) }
        cached = null   // se vuelve a leer con las cámaras de semáforo
        runCatching { list(context) }   // ya, aquí en segundo plano, y no cuando la pida el mapa
        null
    }

    /**
     * Las cámaras de semáforo, de Overpass (OpenStreetMap; una vez por semana sola). Sus servidores
     * públicos se saturan a menudo: si falla, se sigue con las que hay. Devuelve null si va bien.
     */
    suspend fun updateRedLights(context: Context): String? = withContext(Dispatchers.IO) {
        val f = redLightFile(context)
        runCatching {
            val c = URL(OVERPASS).openConnection() as HttpURLConnection
            c.connectTimeout = 15_000; c.readTimeout = 200_000
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("User-Agent", "IGN-GPS (Android)")
            c.outputStream.use { it.write(("data=" + java.net.URLEncoder.encode(RED_LIGHT_QUERY, "UTF-8")).toByteArray()) }
            val text = try { if (c.responseCode == 200) c.inputStream.use { it.readBytes().decodeToString() } else null } finally { c.disconnect() }
            val list = text?.let { RadarList.parseOverpassRedLights(it) }.orEmpty()
            if (list.size < 50) return@withContext "El servidor de OpenStreetMap está saturado: prueba más tarde"
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(RadarList.toCsv(list)); tmp.renameTo(f)
            cached = null
            runCatching { list(context) }
            null
        }.getOrElse { Log.w("GpsDroid", "Semáforos: ${it.message}"); "No se ha podido bajar la lista de semáforos" }
    }

    private fun get(url: String): String? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 60_000
        return try { if (c.responseCode == 200) c.inputStream.use { it.readBytes().decodeToString() } else null } finally { c.disconnect() }
    }
}
