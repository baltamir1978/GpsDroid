package es.altamirano.gps

import android.content.Context
import android.os.SystemClock
import es.altamirano.common.jarvis.JarvisLink
import es.altamirano.gps.core.Geo
import es.altamirano.gps.core.Place
import es.altamirano.gps.core.TravelMode
import es.altamirano.gps.core.Waypoint
import es.altamirano.gps.data.DataUpdateWorker
import es.altamirano.gps.data.Following
import es.altamirano.gps.data.Gps
import es.altamirano.gps.data.Places
import es.altamirano.gps.data.Prefs
import es.altamirano.gps.data.Radars
import es.altamirano.gps.data.Recording
import es.altamirano.gps.data.Routing
import es.altamirano.gps.data.Tiles
import es.altamirano.gps.data.Tracks
import es.altamirano.gps.data.Waypoints
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

/**
 * Lo que Jarvis (el asistente) puede pedirle a la app: los puntos guardados, guiar hasta uno o hasta un
 * sitio buscado por nombre, seguir un track guardado, grabar un
 * track, cómo va lo que se sigue o se graba, y poner al día radares, datos de rutas y mapas guardados.
 * Ver `JarvisLink` en droid-common: sólo contesta a la app de Jarvis, comprobando su firma.
 *
 * Guiar y grabar arrancan un servicio de ubicación, y eso Android sólo lo deja con la app delante: la
 * orden se deja encargada en [pending] y se devuelve `abrir`; Jarvis abre `MainActivity` con [ACTION] y
 * ella la ejecuta. Parar sí se puede desde aquí.
 */
class JarvisDoor : JarvisLink() {
    override val app = "IGN GPS"
    override val about = "GPS de montaña y de coche con mapas del IGN: puntos guardados, guiado hasta un punto (a pie, en bici o en coche, con avisos de radares), grabación de tracks GPX y mapas sin conexión."

    override val orders = listOf(
        Order("puntos", "Los puntos que Bruno tiene guardados, con su altitud y a qué distancia quedan de donde está.", mapOf("buscar" to "parte del nombre (opcional)")),
        Order(
            "guardar_punto", "Guarda un punto: donde está ahora o en las coordenadas que se den.",
            mapOf("nombre" to "cómo llamarlo (opcional)", "lat" to "latitud (opcional)", "lon" to "longitud (opcional)"),
        ),
        Order(
            "ir_a", "Guía hasta un punto guardado, un sitio buscado por nombre o dirección (un pueblo, una calle con número, un refugio) o unas coordenadas: calcula la ruta desde donde está y empieza a dar indicaciones. Si no hay un punto guardado con ese nombre, lo busca como sitio y va al primero; la respuesta dice a cuál y qué otros había. Abre la app: sólo si Bruno tiene Jarvis a la vista.",
            mapOf("punto" to "nombre del punto guardado o del sitio", "sitio" to "buscarlo sólo como sitio, sin mirar los puntos guardados (opcional)", "modo" to "coche | pie | bici (por defecto pie)", "lat" to "en vez de punto (opcional)", "lon" to "en vez de punto (opcional)", "nombre" to "cómo llamar al destino si se dan coordenadas"),
        ),
        Order("buscar_sitio", "Busca un sitio por nombre o dirección (hace falta red) y devuelve los que encuentra con sus coordenadas, los más cercanos primero. No guía: para ir, «ir_a».", mapOf("texto" to "qué buscar")),
        Order(
            "seguir_track", "Sigue un track guardado: lo pinta, dice cuánto queda y avisa si se sale. Sin «track», el último. Abre la app: sólo si Bruno tiene Jarvis a la vista.",
            mapOf("track" to "nombre o parte del nombre (ver «tracks»)", "al_reves" to "true para hacerlo en sentido contrario (opcional)"),
        ),
        Order("parar_ruta", "Deja de guiar o de seguir el track."),
        Order("grabar", "Empieza a grabar un track con el GPS (abre la app: sólo si Bruno tiene Jarvis a la vista). Sigue con la pantalla apagada."),
        Order("parar_grabacion", "Termina y guarda el track que se está grabando."),
        Order("estado", "Qué está haciendo la app: la ruta o el track que sigue (lo que queda, la próxima maniobra, hora de llegada), el track que graba y la posición."),
        Order("tracks", "Los tracks guardados, los últimos primero: distancia, duración y desnivel.", mapOf("cuantos" to "máximo (por defecto 10)")),
        Order(
            "actualizar", "Pone al día los datos: «radares» (radares y cámaras de semáforo), «rutas» (datos de carreteras y caminos para calcular rutas; pesan, van en segundo plano) y «mapas» (las teselas de los mapas guardados). Sin «que», dice de cuándo es cada cosa sin bajar nada.",
            mapOf("que" to "radares | rutas | mapas | todo (opcional)"),
        ),
        Order("radares", "Los avisos de radares: si están activos y a qué distancia avisan; con «activar» los enciende o apaga.", mapOf("activar" to "true | false (opcional)", "distancia_m" to "300 | 500 | 800 | 1000 (opcional)")),
    )

    override fun run(order: String, args: JSONObject): JSONObject = runBlocking {
        val context = context!!
        // `Waypoints` y `Tracks` se preparan en `GpsApp.onCreate`: si aún no, `JarvisLink` reintenta.
        when (order) {
            "puntos" -> {
                val here = Gps.routeStart(context)
                val wanted = plain(args.optString("buscar"))
                val all = Waypoints.list.value.filter { wanted.isEmpty() || plain(it.name).contains(wanted) }
                JSONObject().put("puntos", JSONArray(all.map { w -> point(w).apply { here?.let { put("a", Geo.formatDistance(Geo.distanceM(it.latitude, it.longitude, w.lat, w.lon))) } } }))
                    .apply { Waypoints.target.value?.let { put("destino_marcado", it.name) } }
            }
            "guardar_punto" -> {
                val lat = args.optDouble("lat"); val lon = args.optDouble("lon")
                val w = if (!lat.isNaN() && !lon.isNaN()) Waypoints.add(args.optString("nombre"), lat, lon)
                else {
                    val here = position() ?: return@runBlocking JSONObject().put("error", "no tengo posición ahora mismo (abre IGN GPS para que coja señal y repite)")
                    Waypoints.add(args.optString("nombre"), here.latitude, here.longitude, if (here.hasAltitude()) here.altitude else null)
                }
                JSONObject().put("ok", true).put("guardado", point(w))
            }
            "ir_a" -> {
                val lat = args.optDouble("lat"); val lon = args.optDouble("lon")
                val place = args.optString("sitio")
                var others: List<Place> = emptyList()
                var foundDetail = ""
                val dest = if (!lat.isNaN() && !lon.isNaN()) Waypoint(0, args.optString("nombre").ifBlank { "Destino" }, lat, lon)
                else (if (place.isBlank()) find(args.optString("punto")) else null) ?: run {
                    // No es un punto guardado: se busca como sitio (igual que en el buscador de la app).
                    val query = place.ifBlank { args.optString("punto") }
                    val found = when (val r = Places.search(context, query)) {
                        is Places.Result.Ok -> r.places
                        is Places.Result.Failed -> return@runBlocking JSONObject().put("error", "no hay ningún punto guardado «$query» y no se pudo buscar como sitio: ${r.message}")
                            .put("puntos", JSONArray(Waypoints.list.value.map { it.name }))
                    }
                    val first = found.firstOrNull() ?: return@runBlocking JSONObject().put("error", "no encuentro «$query» ni entre los puntos guardados ni como sitio")
                        .put("puntos", JSONArray(Waypoints.list.value.map { it.name }))
                    others = found.drop(1).take(4)
                    Waypoint(0, first.name, first.lat, first.lon).also { foundDetail = first.detail }
                }
                val mode = when (plain(args.optString("modo"))) { "coche" -> TravelMode.CAR; "bici", "bicicleta" -> TravelMode.BIKE; else -> TravelMode.FOOT }
                if (dest.id != 0L) Waypoints.setTarget(dest)
                pending = { activity -> Following.goTo(activity, dest.name, dest.lat, dest.lon, mode) }
                JSONObject().put("ok", true).put("destino", dest.name).put("modo", mode.label).put("abrir", JSONObject().put("accion", ACTION))
                    .put("nota", "la ruta tarda unos segundos en calcularse; «estado» dice cómo va")
                    .apply {
                        if (dest.id == 0L && lat.isNaN()) {
                            // Dile a Bruno a cuál se va: el primero del buscador no siempre es el que quería.
                            put("donde", foundDetail).put("lat", dest.lat).put("lon", dest.lon)
                            if (others.isNotEmpty()) put("otros_con_ese_nombre", JSONArray(others.map(::place)))
                        }
                    }
            }
            "buscar_sitio" -> when (val r = Places.search(context, args.optString("texto"))) {
                is Places.Result.Failed -> JSONObject().put("error", r.message)
                is Places.Result.Ok -> {
                    val here = Gps.bestGuess()
                    JSONObject().put("sitios", JSONArray(r.places.take(8).map { p ->
                        place(p).apply { here?.let { put("a", Geo.formatDistance(Geo.distanceM(it.latitude, it.longitude, p.lat, p.lon))) } }
                    }))
                }
            }
            "seguir_track" -> {
                val all = Tracks.list()
                val wanted = plain(args.optString("track"))
                val track = (if (wanted.isEmpty()) all.firstOrNull() else all.firstOrNull { plain(it.name) == wanted }
                    ?: all.firstOrNull { plain(it.name).contains(wanted) } ?: all.firstOrNull { t -> wanted.split(' ').all { plain(t.name).contains(it) } })
                    ?: return@runBlocking JSONObject().put("error", if (all.isEmpty()) "no hay tracks guardados" else "no hay ningún track «${args.optString("track")}»")
                        .put("tracks", JSONArray(all.take(15).map { it.name }))
                val reversed = args.optBoolean("al_reves")
                pending = { activity ->
                    Following.start(activity, track.file, reversed)?.let { android.widget.Toast.makeText(activity, it, android.widget.Toast.LENGTH_LONG).show() }
                }
                JSONObject().put("ok", true).put("track", track.name).put("distancia", Geo.formatDistance(track.lengthM))
                    .put("desnivel_subida_m", track.ascentM.roundToInt()).put("al_reves", reversed).put("abrir", JSONObject().put("accion", ACTION))
            }
            "parar_ruta" -> {
                val was = Following.state.value
                if (was != null) Following.stop(context)
                JSONObject().put("ok", true).put("estado", if (was != null) "he dejado de seguir «${was.name}»" else "no se estaba siguiendo nada")
            }
            "grabar" ->
                if (Recording.state.value.active) JSONObject().put("ok", true).put("estado", "ya estaba grabando")
                else {
                    pending = { activity -> Recording.start(activity) }
                    JSONObject().put("ok", true).put("abrir", JSONObject().put("accion", ACTION))
                }
            "parar_grabacion" -> {
                val rec = Recording.state.value
                if (rec.active) Recording.stop(context)
                JSONObject().put("ok", true).put("estado", if (rec.active) "track guardado: ${Geo.formatDistance(rec.lengthM)}" else "no se estaba grabando")
            }
            "estado" -> {
                val out = JSONObject()
                Following.state.value?.let { st -> out.put("siguiendo", JSONObject().put("que", st.name).put("como_va", Following.summary(st))) }
                val rec = Recording.state.value
                if (rec.active) out.put("grabando", JSONObject().put("distancia", Geo.formatDistance(rec.lengthM))
                    .put("minutos", ((SystemClock.elapsedRealtime() - rec.startedElapsed) / 60_000).toInt()).put("puntos", rec.points.size))
                Gps.bestGuess()?.let { out.put("posicion", JSONObject().put("lat", it.latitude).put("lon", it.longitude).apply { if (it.hasAltitude()) put("altitud_m", it.altitude.roundToInt()) }) }
                if (out.length() == 0) out.put("estado", "la app no está siguiendo ni grabando nada")
                out
            }
            "tracks" -> JSONObject().put("tracks", JSONArray(Tracks.list().take(args.optInt("cuantos", 10).coerceIn(1, 40)).map { t ->
                JSONObject().put("nombre", t.name).put("fecha", date(t.modified)).put("distancia", Geo.formatDistance(t.lengthM))
                    .put("desnivel_subida_m", t.ascentM.roundToInt()).apply { t.durationS?.let { put("minutos", it / 60) } }
            }))
            "actualizar" -> update(context, plain(args.optString("que")))
            "radares" -> {
                var s = Radars.settings(context)
                if (args.has("activar") || args.has("distancia_m")) {
                    s = s.copy(enabled = if (args.has("activar")) args.optBoolean("activar") else s.enabled,
                        distanceM = args.optInt("distancia_m", s.distanceM).takeIf { it in es.altamirano.gps.data.RadarSettings.DISTANCES } ?: s.distanceM)
                    Radars.save(context, s)
                }
                JSONObject().put("avisos_activos", s.enabled).put("avisa_a_m", s.distanceM).put("clases", JSONArray(s.kinds.map { it.label }))
                    .put("radares_en_la_lista", Radars.list(context).size).apply { Radars.updatedAt(context)?.let { put("lista_del", date(it)) } }
            }
            else -> JSONObject().put("error", "no sé qué es «$order»")
        }
    }

    private suspend fun update(context: Context, what: String): JSONObject {
        val out = JSONObject()
        // Los mapas guardados son de MapLibre, que se prepara en el hilo principal (con la app cerrada aún no lo está).
        kotlinx.coroutines.withContext(Dispatchers.Main) { Tiles.ensureMapLibre(context) }
        if (what.isEmpty()) {
            Routing.refreshTiles(context)
            return out.put("radares_del", Radars.updatedAt(context)?.let(::date) ?: "los que trae la app")
                .put("camaras_de_semaforo_del", Radars.redLightsUpdatedAt(context)?.let(::date) ?: JSONObject.NULL)
                .put("datos_de_rutas", JSONArray(Routing.tiles.value.map { JSONObject().put("cuadro", it.name).put("del", date(it.modified)) }))
                .put("mapas_guardados", JSONArray(Tiles.saved().map { (layer, saved) -> JSONObject().put("mapa", layer.label).put("zonas", saved.regions).put("del", saved.oldest?.let(::date) ?: JSONObject.NULL) }))
        }
        if (!Prefs(context).online) return out.put("error", "«Usar la red» está apagado en los ajustes de IGN GPS")
        val all = what == "todo"
        if (all || what == "radares") {
            // La lista de radares es pequeña: se espera. Las cámaras (Overpass) pueden tardar minutos: detrás.
            out.put("radares", withTimeoutOrNull(25_000L) { Radars.updateRadars(context) ?: "al día (${Radars.list(context).size})" } ?: "sigue bajando")
            background.launch { Radars.updateRedLights(context) }
            out.put("camaras_de_semaforo", "actualizándose en segundo plano")
        }
        if (all || what == "rutas") { DataUpdateWorker.updateRoutesNow(context); out.put("rutas", "mirando si hay datos nuevos; lo que haya se baja en segundo plano") }
        if (all || what == "mapas") {
            val saved = Tiles.saved().keys
            background.launch { saved.forEach { Tiles.renew(it) } }
            out.put("mapas", if (saved.isEmpty()) "no hay mapas guardados" else "renovando ${saved.size} mapas guardados (sólo se baja lo que haya cambiado; termina al abrir la app)")
        }
        if (out.length() == 0) out.put("error", "«que» tiene que ser radares, rutas, mapas o todo")
        return out
    }

    /** La posición de ahora; con la app cerrada el GPS está apagado: se enciende un momento. */
    private suspend fun position(): android.location.Location? {
        Gps.bestGuess()?.let { return it }
        if (!Gps.hasPermission()) return null
        Gps.acquire("jarvis-punto")
        return try {
            withTimeoutOrNull(20_000L) { var l = Gps.bestGuess(); while (l == null) { kotlinx.coroutines.delay(500); l = Gps.bestGuess() }; l }
        } finally { Gps.release("jarvis-punto") }
    }

    private fun find(name: String): Waypoint? {
        val wanted = plain(name).ifEmpty { return Waypoints.target.value }
        val all = Waypoints.list.value
        return all.firstOrNull { plain(it.name) == wanted } ?: all.firstOrNull { plain(it.name).contains(wanted) }
            ?: all.firstOrNull { w -> wanted.split(' ').all { plain(w.name).contains(it) } }
    }

    private fun place(p: Place) = JSONObject().put("nombre", p.name).put("donde", p.detail).put("lat", p.lat).put("lon", p.lon)

    private fun point(w: Waypoint) = JSONObject().put("nombre", w.name).put("lat", w.lat).put("lon", w.lon).apply { w.ele?.let { put("altitud_m", it.roundToInt()) } }

    private fun plain(s: String) = Normalizer.normalize(s.lowercase().trim(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    private fun date(ms: Long) = DAY.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

    companion object {
        /** La acción con la que Jarvis abre la app para que haga lo encargado. */
        const val ACTION = "es.altamirano.gps.JARVIS"
        private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d/M/yyyy HH:mm")
        private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** Lo encargado que espera a que la app esté delante (se usa una vez; caduca al minuto). */
        @Volatile private var pending: ((Context) -> Unit)? = null
            set(value) { field = value; pendingAt = SystemClock.elapsedRealtime() }
        @Volatile private var pendingAt = 0L

        fun takePending(): ((Context) -> Unit)? {
            val p = pending.takeIf { SystemClock.elapsedRealtime() - pendingAt < 60_000L }
            pending = null
            return p
        }
    }
}
