package es.altamirano.gps.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import es.altamirano.gps.R
import es.altamirano.gps.core.Altitude
import es.altamirano.gps.core.Direction
import es.altamirano.gps.core.FollowEvent
import es.altamirano.gps.core.FollowFix
import es.altamirano.gps.core.FollowRoute
import es.altamirano.gps.core.FollowStatus
import es.altamirano.gps.core.Geo
import es.altamirano.gps.core.Gpx
import es.altamirano.gps.core.NextManeuver
import es.altamirano.gps.core.PlannedRoute
import es.altamirano.gps.core.RouteGuide
import es.altamirano.gps.core.TrackFollower
import es.altamirano.gps.core.TravelMode
import es.altamirano.gps.ui.MainActivity

import es.altamirano.gps.ui.travelHeading
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** Ir a un sitio por una ruta calculada (BRouter): adónde, cómo y la siguiente maniobra. */
/** La última posición de verdad en la ruta: desde ella se estima sin GPS ([es.altamirano.gps.core.DeadReckoning]). */
private class LastReal(val route: FollowRoute, val alongM: Double, val speed: Double?, val atNanos: Long, val remainingS: Long?)

data class Navigation(
    val destName: String, val destLat: Double, val destLon: Double, val mode: TravelMode,
    val guide: RouteGuide, val next: NextManeuver? = null,
    /** Recalculando tras salirse de la ruta. */
    val rerouting: Boolean = false,
)

/**
 * El track que se sigue y cómo vas. [fix] es null hasta la primera posición. [file] es el GPX si se
 * sigue un track guardado; con una ruta calculada es null y va [nav].
 */
data class FollowState(
    val name: String, val file: File?, val reversed: Boolean, val route: FollowRoute,
    val fix: FollowFix? = null, val nav: Navigation? = null,
    /** En coche: el radar que viene (a menos de 500 m) o el tramo de radar en el que estás. */
    val radar: es.altamirano.gps.core.RadarAlert? = null,
)

/**
 * Seguir un track o una ruta: guía diciendo cuánto queda, el desnivel que falta y la hora de llegada,
 * y avisa (vibra y suena) si te sales, al volver y al llegar. Con una ruta de BRouter, además, enseña
 * cada giro (sin voz: Bruno no la quiere) y, si te sales, calcula otra desde donde estés; en coche,
 * los radares con un pitido suave. Corre en un servicio en
 * primer plano, como la grabación, para que funcione con el móvil en el bolsillo; es independiente
 * de grabar (se pueden hacer las dos cosas a la vez).
 */
object Following {
    private val _state = MutableStateFlow<FollowState?>(null)
    val state: StateFlow<FollowState?> = _state.asStateFlow()

    /**
     * En un túnel, la posición estimada sobre la ruta ([es.altamirano.gps.core.DeadReckoning]), una por
     * segundo, con proveedor «estimada»; null en cuanto hay GPS. Sólo para pintar la flecha en el coche:
     * guiar, grabar y los radares siguen sólo con posiciones de verdad.
     */
    private val _estimate = MutableStateFlow<android.location.Location?>(null)
    val estimate: StateFlow<android.location.Location?> = _estimate.asStateFlow()
    internal fun setEstimate(l: android.location.Location?) { _estimate.value = l }

    /** Lo que pinta el coche como tu posición: la del GPS o, si es más nueva (túnel), la estimada. */
    val carPosition = kotlinx.coroutines.flow.combine(Gps.position, estimate) { g, e ->
        if (e != null && (g == null || e.elapsedRealtimeNanos > g.elapsedRealtimeNanos)) e else g
    }

    /** Sube al empezar a seguir: la app pasa al mapa y encuadra el track. */
    private val _fitRequest = MutableStateFlow(0)
    val fitRequest: StateFlow<Int> = _fitRequest.asStateFlow()

    /** Seguir un track guardado. null si se pudo; si no, lo que haya que decir. */
    fun start(context: Context, file: File, reversed: Boolean): String? {
        val track = runCatching { Gpx.parse(file.readText(), file.nameWithoutExtension) }.getOrNull()
        if (track == null || track.points.size < 2) return "El track no tiene puntos suficientes para seguirlo"
        val route = FollowRoute(track.points).let { if (reversed) it.reversed() else it }
        return begin(context, FollowState(track.name, file, reversed, route))
    }

    /** Ir por una ruta calculada hasta un destino. */
    fun startRoute(context: Context, planned: PlannedRoute, destName: String, destLat: Double, destLon: Double, mode: TravelMode): String? {
        val guide = RouteGuide(planned, mode.announceM, plannedTimes = mode == TravelMode.CAR)
        return begin(context, FollowState("Ruta a «$destName»", null, false, guide.follow,
            nav = Navigation(destName, destLat, destLon, mode, guide)))
    }

    // --- Retomar lo que se seguía si el sistema mató la app ------------------------------------

    private const val PENDING = "follow_pending"
    /** Pasado esto ya no se retoma: sería otro día y otro plan. */
    private const val PENDING_MAX_AGE_MS = 12L * 3600 * 1000
    @Volatile private var resuming = false
    private val resumeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private fun prefs(context: Context) = context.getSharedPreferences("gps", Context.MODE_PRIVATE)

    /** Apunta qué se sigue: un track (fichero y sentido) o una ruta (destino y modo; la ruta se vuelve a calcular). */
    private fun remember(context: Context, st: FollowState) {
        val now = System.currentTimeMillis()
        val text = st.nav?.let { n -> "route|$now|${n.mode.name}|${n.destLat}|${n.destLon}|${n.destName}" }
            ?: st.file?.let { f -> "track|$now|${st.reversed}|${f.absolutePath}" }
        prefs(context).edit().putString(PENDING, text).apply()
    }

    internal fun forget(context: Context) { prefs(context).edit().remove(PENDING).apply() }

    /**
     * Al abrir la app: si se estaba siguiendo algo y no se paró (el sistema mató la app, se acabó la
     * batería), se retoma. Antes la ruta se perdía sin más y había que volver a buscar el destino.
     * Un track se sigue tal cual; una ruta se calcula de nuevo desde donde estés ahora.
     */
    fun resumeIfInterrupted(context: Context) {
        if (_state.value != null || resuming) return
        val app = context.applicationContext
        val parts = prefs(app).getString(PENDING, null)?.split('|', limit = 6) ?: return
        val at = parts.getOrNull(1)?.toLongOrNull() ?: 0L
        if (System.currentTimeMillis() - at > PENDING_MAX_AGE_MS || !Gps.hasPermission()) { forget(app); return }
        when (parts[0]) {
            "track" -> {
                val file = File(parts.getOrNull(3).orEmpty())
                if (parts.size < 4 || !file.exists() || start(app, file, parts[2] == "true") != null) forget(app)
            }
            "route" -> {
                val mode = runCatching { TravelMode.valueOf(parts[2]) }.getOrNull()
                val lat = parts.getOrNull(3)?.toDoubleOrNull(); val lon = parts.getOrNull(4)?.toDoubleOrNull()
                val name = parts.getOrNull(5)
                if (mode == null || lat == null || lon == null || name == null) { forget(app); return }
                resuming = true
                android.widget.Toast.makeText(app, "Retomando la ruta a «$name»…", android.widget.Toast.LENGTH_LONG).show()
                resumeScope.launch {
                    Gps.acquire("retomar")
                    try {
                        val here = kotlinx.coroutines.withTimeoutOrNull(60_000L) {
                            Gps.position.filterNotNull().first { Gps.isFresh(it) }
                        } ?: return@launch
                        val r = Routing.route(app, here.latitude to here.longitude, lat to lon, mode)
                        // Si mientras tanto se ha empezado otra cosa a mano, manda eso.
                        if (r is Routing.Result.Ok && _state.value == null) startRoute(app, r.route, name, lat, lon, mode)
                    } finally {
                        Gps.release("retomar")
                        resuming = false
                    }
                }
            }
            else -> forget(app)
        }
    }

    /**
     * Ir a un sitio sin pasar por la vista previa (lo pide Jarvis: «llévame a la Fuente de la Teja»): espera
     * a tener posición, calcula la ruta y empieza a guiar. Con la app delante: el servicio no arranca desde el fondo.
     */
    fun goTo(context: Context, name: String, lat: Double, lon: Double, mode: TravelMode) {
        val app = context.applicationContext
        if (resuming) return
        if (!Gps.hasPermission()) { android.widget.Toast.makeText(app, "Falta el permiso de ubicación", android.widget.Toast.LENGTH_LONG).show(); return }
        resuming = true
        android.widget.Toast.makeText(app, "Calculando la ruta a «$name»…", android.widget.Toast.LENGTH_LONG).show()
        resumeScope.launch {
            Gps.acquire("jarvis")
            try {
                val here = kotlinx.coroutines.withTimeoutOrNull(60_000L) { Gps.position.filterNotNull().first { Gps.isFresh(it) } }
                val problem = if (here == null) "Sin posición: no puedo calcular la ruta"
                else when (val r = Routing.route(app, here.latitude to here.longitude, lat to lon, mode)) {
                    is Routing.Result.Ok -> { if (_state.value != null) stop(app); startRoute(app, r.route, name, lat, lon, mode) }
                    is Routing.Result.MissingTiles -> "Faltan los datos de rutas de la zona"
                    is Routing.Result.Failed -> r.message
                }
                problem?.let { android.widget.Toast.makeText(app, it, android.widget.Toast.LENGTH_LONG).show() }
            } finally {
                Gps.release("jarvis")
                resuming = false
            }
        }
    }

    private fun begin(context: Context, st: FollowState): String? {
        remember(context, st)
        _state.value = st
        _fitRequest.value++
        Tracks.close()   // lo seguido ya se pinta; abierto saldría dos veces
        runCatching {
            context.startForegroundService(Intent(context, FollowService::class.java).setAction(FollowService.START))
        }.onFailure { _state.value = null; forget(context); return "No se pudo empezar" }
        return null
    }

    fun stop(context: Context) {
        forget(context)
        _state.value = null
        context.startService(Intent(context, FollowService::class.java).setAction(FollowService.STOP))
    }

    internal fun set(st: FollowState?) { _state.value = st }

    /** Lo que se enseña en una línea (notificación, coche): según estés en el track o no. */
    fun summary(st: FollowState): String {
        val f = st.fix ?: return "Esperando al GPS…"
        if (st.nav?.rerouting == true) return "Recalculando la ruta…"
        return when (f.status) {
            FollowStatus.ARRIVED -> if (st.nav != null) {
                val last = st.route.points.last()
                val gap = Geo.distanceM(last.lat, last.lon, st.nav.destLat, st.nav.destLon)
                if (gap > 50) "Fin del camino: «${st.nav.destName}» a ${Geo.formatDistance(gap)} al " +
                    Direction.cardinal(Direction.bearingDeg(last.lat, last.lon, st.nav.destLat, st.nav.destLon))
                else "Has llegado a «${st.nav.destName}»"
            } else "Has llegado al final del track"
            FollowStatus.APPROACHING -> "${if (st.nav != null) "La ruta empieza" else "El track queda"} a ${Geo.formatDistance(f.match.offM)} al ${Direction.cardinal(f.bearingToTrack)}"
            FollowStatus.OFF_TRACK -> "Fuera ${if (st.nav != null) "de la ruta" else "del track"}: a ${Geo.formatDistance(f.match.offM)}, vuelve hacia el ${Direction.cardinalName(f.bearingToTrack)}"
            FollowStatus.ON_TRACK -> st.nav?.next?.let { n -> "En ${Geo.formatDistance(n.distanceM)}, ${n.maneuver.phrase()} · ${remainingText(f)}" }
                ?: remainingText(f)
        }
    }

    /** "Quedan 4,2 km · ↑ 320 m ↓ 120 m · llegada 13:45". */
    fun remainingText(f: FollowFix): String = buildList {
        add("Quedan ${Geo.formatDistance(f.remainingM)}")
        val up = f.remainingAscentM; val down = f.remainingDescentM
        if (up != null && down != null && (up >= 1 || down >= 1)) add("↑ ${Altitude.format(up)} ↓ ${Altitude.format(down)}")
        f.remainingS?.let { add("llegada " + LocalTime.now().plusSeconds(it).format(DateTimeFormatter.ofPattern("HH:mm"))) }
    }.joinToString(" · ")
}

class FollowService : Service() {
    companion object {
        const val START = "start"
        const val STOP = "stop"
        private const val CHANNEL = "following"
        private const val ALERTS = "following-alerts"
        private const val NOTIFICATION_ID = 2
        private const val ALERT_ID = 3
        private const val OWNER = "following"
        /** Entre dos recálculos, como poco (BRouter tarda y gasta batería). */
        private const val REROUTE_EVERY_MS = 20_000L
        /** Antes de llegar a la ruta, cuánto puedes alejarte de ella (sobre lo más cerca que estuviste) sin recalcular. */
        private const val APPROACH_SLACK_M = 50.0
    }

    private var scope: CoroutineScope? = null
    private var lastText = ""
    private var lastReroute = 0L
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> begin()
            STOP -> finish()
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Seguir un track", NotificationManager.IMPORTANCE_LOW))
        // Los avisos, en su propio canal con sonido y vibración: se oyen con el móvil en el bolsillo
        // y se pueden silenciar aparte en los ajustes de Android.
        nm.createNotificationChannel(NotificationChannel(ALERTS, "Avisos al seguir un track", NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 400, 200, 400, 200, 400)
        })
        val st = Following.state.value ?: run { stopSelf(); return }
        val ok = runCatching {
            startForeground(NOTIFICATION_ID, notification(st.name, "Esperando al GPS…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        }.isSuccess
        if (!ok) { Following.set(null); stopSelf(); return }

        // Seguir otra cosa con una ya en marcha: se empieza de nuevo con la nueva.
        scope?.cancel()
        nm.cancel(ALERT_ID)
        Gps.acquire(OWNER)
        // Con red ahora, los mapas de todo el camino (±500 m): más adelante puede no haber cobertura.
        Tiles.saveAlong(this, st.route.points, car = st.nav?.mode == TravelMode.CAR)
        var follower = TrackFollower(st.route)
        var route = st.route
        // Antes de llegar a la ruta: lo más cerca que has estado de ella (para ver si te alejas).
        var closestApproach = Double.MAX_VALUE
        // En coche, los radares de la DGT que hay en la ruta (se rehace con cada ruta nueva).
        val radarsOn = st.nav?.mode == TravelMode.CAR && Radars.settings(this).enabled
        if (radarsOn) Radars.refreshIfOld(this)
        // Con los ajustes de ahora (distancia, clases) y la fecha de hoy (los móviles anunciados).
        fun newRadarGuide(r: FollowRoute) = Radars.settings(this).let { s ->
            es.altamirano.gps.core.RadarGuide(r, Radars.list(this), s.distanceM.toDouble(), s.kinds, java.time.LocalDate.now().toString())
        }
        var radarGuide = if (radarsOn) newRadarGuide(st.route) else null
        // Cambiar los ajustes (desde el móvil o el coche) con la ruta en marcha: se rehace la guía.
        var radarSettings = Radars.settings(this)
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        scope = s
        // Lo último que se supo yendo por la ruta en coche (para estimar en los túneles).
        var lastReal: LastReal? = null
        s.launch {
            while (true) {
                kotlinx.coroutines.delay(1000)
                val r = lastReal ?: continue
                val cur = Following.state.value ?: continue
                val nav = cur.nav ?: continue
                val fix = cur.fix ?: continue
                // Con una ruta nueva o recalculando, nada: lo de antes ya no vale.
                if (cur.route !== r.route || nav.rerouting || fix.status != FollowStatus.ON_TRACK) { Following.setEstimate(null); continue }
                val age = (SystemClock.elapsedRealtimeNanos() - r.atNanos) / 1e9
                val est = es.altamirano.gps.core.DeadReckoning.alongM(r.alongM, r.speed, age, r.route.totalM)
                if (est == null) { Following.setEstimate(null); continue }
                val (lat, lon, bearing) = r.route.positionAt(est)
                Following.setEstimate(android.location.Location("estimada").apply {
                    latitude = lat; longitude = lon; this.bearing = bearing.toFloat(); speed = (r.speed ?: 0.0).toFloat()
                    accuracy = 30f; time = System.currentTimeMillis(); elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                })
                Following.set(cur.copy(
                    fix = fix.copy(remainingM = r.route.totalM - est, remainingS = r.remainingS?.let { (it - age.toLong()).coerceAtLeast(0) }),
                    nav = nav.copy(next = nav.guide.next(est))))
            }
        }
        s.launch {
            Gps.position.filterNotNull().collect { loc ->
                if (!Gps.isFresh(loc)) return@collect
                Following.setEstimate(null)   // con GPS, nada de estimas
                var cur = Following.state.value ?: return@collect
                // Una ruta nueva (recalculada): se sigue desde cero.
                if (cur.route !== route) {
                    // La corrección de los tiempos sigue con la ruta nueva (la hora de llegada no salta).
                    route = cur.route; follower = TrackFollower(route, startFactor = follower.factor); closestApproach = Double.MAX_VALUE
                    if (radarsOn) radarGuide = newRadarGuide(route)
                }
                val event = follower.update(loc.latitude, loc.longitude, if (loc.hasAccuracy()) loc.accuracy.toDouble() else null,
                    loc.elapsedRealtimeNanos / 1e9)
                val fix = follower.last ?: return@collect
                val nav = cur.nav
                if (nav != null) {
                    cur = cur.copy(nav = nav.copy(next = if (fix.status == FollowStatus.ARRIVED) null else nav.guide.next(fix.match.alongM)))
                    // Sin haber llegado aún a la ruta (en coche suele empezar en la calle de al lado):
                    // si te vas alejando de ella, es que vas por otro sitio.
                    val awayFromStart = fix.status == FollowStatus.APPROACHING && fix.match.offM > closestApproach + APPROACH_SLACK_M
                    if (fix.status == FollowStatus.APPROACHING) closestApproach = minOf(closestApproach, fix.match.offM)
                    // Fuera de la ruta: otra desde aquí (no de nuevo hasta pasados unos segundos).
                    if ((fix.status == FollowStatus.OFF_TRACK || awayFromStart) && !nav.rerouting &&
                        SystemClock.elapsedRealtime() - lastReroute >= REROUTE_EVERY_MS) {
                        reroute(loc.latitude to loc.longitude, loc.travelHeading(1f))
                        cur = cur.copy(nav = cur.nav?.copy(rerouting = true))
                    }
                }
                var radarSay: es.altamirano.gps.core.RadarAlert? = null
                if (st.nav?.mode == TravelMode.CAR) {
                    val s = Radars.settings(this@FollowService)
                    if (s != radarSettings) { radarSettings = s; radarGuide = if (s.enabled) newRadarGuide(route) else null }
                }
                radarGuide?.let { g ->
                    val (sayR, showR) = if (fix.status == FollowStatus.ON_TRACK) g.update(fix.match.alongM) else null to null
                    radarSay = sayR
                    cur = cur.copy(radar = showR)
                }
                Following.set(cur.copy(fix = fix))
                lastReal = if (nav?.mode == TravelMode.CAR && fix.status == FollowStatus.ON_TRACK)
                    LastReal(route, fix.match.alongM, loc.speed.toDouble().takeIf { loc.hasSpeed() }, loc.elapsedRealtimeNanos, fix.remainingS)
                else null
                radarSay?.let { radarAlert(it) }
                event?.let { alert(it, Following.state.value ?: cur) }
                val text = Following.state.value?.let { Following.summary(it) } ?: return@collect
                if (text != lastText) { lastText = text; nm.notify(NOTIFICATION_ID, notification(cur.name, text)) }
            }
        }
    }

    private fun reroute(from: Pair<Double, Double>, heading: Float?) {
        val nav = Following.state.value?.nav ?: return
        lastReroute = SystemClock.elapsedRealtime()
        scope?.launch {
            val r = Routing.route(this@FollowService, from, nav.destLat to nav.destLon, nav.mode, heading)
            val cur = Following.state.value ?: return@launch
            val curNav = cur.nav ?: return@launch
            when (r) {
                is Routing.Result.Ok -> {
                    val guide = RouteGuide(r.route, nav.mode.announceM, plannedTimes = nav.mode == TravelMode.CAR)
                    Following.set(cur.copy(route = guide.follow, fix = null, nav = curNav.copy(guide = guide, next = null, rerouting = false)))
                    Tiles.saveAlong(this@FollowService, r.route.points, car = nav.mode == TravelMode.CAR)
                }
                // Sin ruta nueva se sigue con la de antes (y la flecha hacia ella); se reintenta más tarde.
                is Routing.Result.Failed, is Routing.Result.MissingTiles -> Following.set(cur.copy(nav = curNav.copy(rerouting = false)))
            }
        }
    }

    // --- Avisos y notificaciones -----------------------------------------------------------------

    private fun alert(e: FollowEvent, st: FollowState) {
        val nm = getSystemService(NotificationManager::class.java)
        val ofWhat = if (st.nav != null) "de la ruta" else "del track"
        when (e) {
            FollowEvent.LEFT_TRACK -> {
                // Con ruta se recalcula sola: sin sonido de notificación.
                if (st.nav != null) return
                nm.notify(ALERT_ID, alertNotification("Te has salido $ofWhat", Following.summary(st)))
            }
            FollowEvent.ARRIVED -> {
                val gap = st.nav?.let { n -> st.route.points.last().let { Geo.distanceM(it.lat, it.lon, n.destLat, n.destLon) } } ?: 0.0
                if (st.nav != null && gap > es.altamirano.gps.ui.END_GAP_M) {
                    // Se acabó el camino conocido pero el punto está más allá: «ir hacia aquí» con la flecha.
                    Waypoints.list.value.firstOrNull { it.lat == st.nav.destLat && it.lon == st.nav.destLon }?.let { Waypoints.setTarget(it) }
                    val last = st.route.points.last()
                    val text = "Fin del camino: «${st.nav.destName}» queda a ${Geo.formatDistance(gap)} al " +
                        Direction.cardinalName(Direction.bearingDeg(last.lat, last.lon, st.nav.destLat, st.nav.destLon))
                    nm.notify(ALERT_ID, alertNotification("Fin del camino", text))
                    return
                }
                val text = if (st.nav != null) "Has llegado a «${st.nav.destName}»" else "Final de «${st.name}»"
                nm.notify(ALERT_ID, alertNotification("Has llegado", text))
            }
            FollowEvent.BACK_ON_TRACK -> {
                // Volver no necesita sonar: se quita el aviso y un toque corto basta.
                nm.cancel(ALERT_ID)
                runCatching { getSystemService(Vibrator::class.java).vibrate(VibrationEffect.createOneShot(150, VibrationEffect.DEFAULT_AMPLITUDE)) }
            }
        }
    }

    /** Un radar a la vista: un pitido suave (con «Sólo en pantalla», ni eso: basta la franja roja). */
    private fun radarAlert(@Suppress("UNUSED_PARAMETER") a: es.altamirano.gps.core.RadarAlert) {
        if (Radars.settings(this).mode == RadarAlertMode.SOUND) Beeper.beep(this)
    }

    private fun finish() {
        Following.forget(this)
        scope?.cancel(); scope = null
        Following.setEstimate(null)
        Gps.release(OWNER)
        getSystemService(NotificationManager::class.java).cancel(ALERT_ID)
        Following.set(null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (scope != null) finish()
        super.onDestroy()
    }

    private fun openApp() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE)

    private fun notification(name: String, text: String): Notification {
        val stop = PendingIntent.getService(this, 2, Intent(this, FollowService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (name.startsWith("Ruta")) name else "Siguiendo «$name»")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp())
            .addAction(Notification.Action.Builder(null, "Parar", stop).build())
            .build()
    }

    private fun alertNotification(title: String, text: String): Notification = Notification.Builder(this, ALERTS)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(title)
        .setContentText(text)
        .setCategory(Notification.CATEGORY_NAVIGATION)
        .setAutoCancel(true)
        .setContentIntent(openApp())
        .build()
}
