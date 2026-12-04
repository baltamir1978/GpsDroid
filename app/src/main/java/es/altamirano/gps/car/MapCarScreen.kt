package es.altamirano.gps.car

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.NavigationManager
import androidx.car.app.navigation.NavigationManagerCallback
import es.altamirano.gps.data.Routing
import es.altamirano.gps.data.RoutePreview
import es.altamirano.gps.data.Tiles
import es.altamirano.gps.core.TravelMode
import androidx.car.app.navigation.model.RoutingInfo
import androidx.car.app.navigation.model.Step
import androidx.car.app.navigation.model.Maneuver
import es.altamirano.gps.core.Maneuver.Kind as MKind
import androidx.car.app.model.Distance
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.TravelEstimate
import androidx.car.app.navigation.model.Trip
import androidx.car.app.navigation.model.Destination
import java.time.ZonedDateTime
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import es.altamirano.gps.R
import es.altamirano.gps.core.Direction
import es.altamirano.gps.core.Geo
import es.altamirano.gps.data.Gps
import es.altamirano.gps.data.FollowState
import es.altamirano.gps.data.Following
import es.altamirano.gps.core.FollowStatus
import es.altamirano.gps.data.altitudeMsl
import es.altamirano.gps.data.Recording
import es.altamirano.gps.data.Waypoints
import es.altamirano.gps.ui.MapColors
import es.altamirano.gps.ui.travelHeading
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * La pantalla del coche: el mapa a pantalla completa con dos tiras de botones (las que permite la
 * plantilla de navegación: cuatro y cuatro) y, si hay destino, una tarjeta con la flecha, la
 * distancia y hacia dónde queda.
 */
class MapCarScreen(car: CarContext) : Screen(car) {
    private val renderer = CarMapRenderer(car, car.isDarkMode)
    /** Lo que enseña la tarjeta; sólo se rehace la plantilla si cambia (el coche limita los refrescos). */
    private var card: Card? = null
    private var recording = Recording.state.value.active
    private var lastInvalidate = 0L

    private data class Card(val title: String, val text: String, val arrowDeg: Int?, val step: StepCard? = null)

    /** La maniobra de una ruta, con la distancia ya redondeada (para no rehacer la plantilla a cada metro). */
    private data class StepCard(val kind: MKind, val exit: Int, val angle: Int, val distanceM: Int,
                                val cue: String, val then: String?,
                                /** Lo que queda hasta el destino (a 100 m) y en segundos (al minuto), para la línea de abajo. */
                                val remainingM: Int = 0, val remainingS: Long? = null,
                                /** La maniobra sola (sin el radar) y el destino, para el head-up y el cuadro. */
                                val name: String = cue, val destName: String = "",
                                /** La calle por la que se sigue tras la maniobra, si se sabe. */
                                val road: String? = null)

    /** Hay una ruta en marcha (para los botones). */
    private var navigating = false
    /** Se le ha dicho al coche que estamos navegando (para el cuadro de instrumentos, el head-up y su botón de parar). */
    private var told = false
    private var following = Following.state.value != null
    private val nav by lazy { carContext.getCarService(NavigationManager::class.java) }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(renderer)
                renderer.onFollowChanged = { invalidate() }
                // El coche puede parar la navegación por su cuenta (sus mandos, otra app de navegación).
                nav.setNavigationManagerCallback(object : NavigationManagerCallback {
                    override fun onStopNavigation() { told = false; navigating = false; Following.stop(carContext) }
                })
            }
            override fun onStart(owner: LifecycleOwner) = Gps.acquire(OWNER)
            override fun onStop(owner: LifecycleOwner) = Gps.release(OWNER)
            override fun onDestroy(owner: LifecycleOwner) {
                if (told) runCatching { nav.navigationEnded() }
                runCatching { nav.clearNavigationManagerCallback() }
                carContext.getCarService(AppManager::class.java).setSurfaceCallback(null)
                renderer.release()
            }
        })
        // Las rutas posibles (al elegir destino o con el botón de las dos flechas), en el mapa del coche.
        // Sin repeatOnLifecycle: mientras se eligen, la lista de rutas tapa esta pantalla y el coche la para
        // (onStop), así que sólo llegaba la primera ruta y ni las alternativas, que se calculan después, ni
        // el cambio de elegida se pintaban (Bruno, 4-dic-2026). El mapa se sigue viendo debajo de la lista.
        lifecycleScope.launch { RoutePreview.state.collect { renderer.showPreview(it) } }
        // Los ajustes de radares (clases, encendido) cambian lo que se pinta en el mapa.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { es.altamirano.gps.data.Radars.settingsFlow(carContext).collect { renderer.radarsChanged() } }
        }
        // Lo que se le cuenta al coche (empieza o acaba la ruta, la maniobra para el head-up y el cuadro),
        // también con esta pantalla tapada por otra app (la radio en la pantalla principal): antes iba en
        // el bloque de abajo, que sólo corre con el mapa a la vista, y el head-up se quedaba en la
        // primera maniobra (Bruno, 29-nov-2026). La posición sigue llegando: la pide FollowService.
        lifecycleScope.launch {
            combine(Following.carPosition, Waypoints.target, Recording.state, Following.state) { loc, t, rec, fol -> Five(loc, t, rec, fol, Unit) }
                .collect { (loc, t, rec, fol) ->
                    val navNow = fol?.nav != null
                    if (navNow != told) {
                        told = navNow
                        runCatching { if (navNow) nav.navigationStarted() else nav.navigationEnded() }
                        // Al empezar, el mapa vuelve a seguirte.
                        if (navNow) renderer.follow = true
                        lastTrip = null
                    }
                    if (told) sendTrip(cardFor(loc, t, rec, fol), fol)
                }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(Following.carPosition, Waypoints.list, Waypoints.target, Recording.state, Following.state) { loc, pts, t, rec, fol -> Five(loc, pts, t, rec, fol) }
                    .collect { (loc, pts, t, rec, fol) ->
                        renderer.update(loc, pts, t, rec.points, fol)
                        val navNow = fol?.nav != null
                        if (navNow != navigating) { navigating = navNow; invalidate() }
                        if ((fol != null) != following) { following = fol != null; invalidate() }
                        val newCard = cardFor(loc, t, rec, fol)
                        renderer.setPanel(panelFor(newCard))
                        // La tarjeta se pinta en el mapa: la plantilla sólo se rehace por los botones (grabar).
                        card = newCard
                        if (rec.active != recording) { recording = rec.active; lastInvalidate = SystemClock.elapsedRealtime(); invalidate() }
                    }
            }
        }
    }

    /** Las calles ya preguntadas (por el punto donde se mira) y las que están en camino. */
    private val streets = HashMap<String, String?>()
    private val asking = HashSet<String>()

    /**
     * La calle por la que se sigue después de [m]: la de un punto 40 m más allá en la ruta (en el cruce
     * mismo saldría a veces la calle de la que vienes), preguntada a CartoCiudad una vez por maniobra.
     * BRouter no da nombres de calles, y sin ellos Android Auto ponía en el head-up la del primer giro
     * («por Plaza de Cristo Rey») durante todo el viaje (Bruno, 29-nov-2026). Sin red, null.
     */
    private fun streetAfter(fol: FollowState, m: es.altamirano.gps.core.Maneuver): String? {
        val pts = fol.route.points
        if (m.index !in pts.indices || m.kind == MKind.END) return null
        var i = m.index; var d = 0.0
        while (i + 1 < pts.size && d < 40) { d += Geo.distanceM(pts[i].lat, pts[i].lon, pts[i + 1].lat, pts[i + 1].lon); i++ }
        val p = pts[i]
        val key = "%.5f,%.5f".format(java.util.Locale.ROOT, p.lat, p.lon)
        if (streets.containsKey(key)) return streets[key]
        if (key in asking || !Tiles.canUseNetwork(carContext)) return null
        asking += key
        lifecycleScope.launch {
            val name = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { es.altamirano.gps.data.Places.streetAt(p.lat, p.lon) }
            streets[key] = name; asking -= key
        }
        return null
    }

    private data class Five<A, B, C, D, E>(val a: A, val b: B, val c: C, val d: D, val e: E)

    private fun cardFor(loc: android.location.Location?, t: es.altamirano.gps.core.Waypoint?, rec: es.altamirano.gps.data.RecordingState,
                        fol: FollowState?): Card? {
        val fresh = loc?.takeIf { Gps.isFresh(it) }
        val recText = if (rec.active) "Grabando · ${Geo.formatDistance(rec.lengthM)}" else null
        // Un destino manda sobre el track (se ha elegido después, desde el coche o el móvil).
        if (t == null && fol != null) {
            val next = fol.nav?.next
            val f = fol.fix
            // También antes de llegar a la ruta (tras recalcular, la nueva empieza en la calle de al lado: la
            // maniobra ya vale) y sin GPS reciente (en un túnel, la última que se supo; la distancia se queda
            // quieta hasta que vuelve la señal). Antes, en esos casos el head-up se quedaba en blanco.
            if (next != null && f != null && (f.status == FollowStatus.ON_TRACK || f.status == FollowStatus.APPROACHING) &&
                fol.nav.rerouting.not()) {
                val d = next.distanceM.let { if (it < 1000) (it / 10).roundToInt() * 10 else (it / 100).roundToInt() * 100 }
                // Un radar a la vista va en la misma tarjeta, detrás de la maniobra (a 50 m: no rehacerla a cada metro).
                val radar = fol.radar?.let { r -> " · " + r.copy(distanceM = (r.distanceM / 50).roundToInt() * 50.0).line() } ?: ""
                val road = streetAfter(fol, next.maneuver)
                val title = next.maneuver.title() + (road?.let { " por $it" } ?: "")
                return Card(title, Following.remainingText(f.copy(remainingM = (f.remainingM / 100).roundToInt() * 100.0)),
                    null, StepCard(next.maneuver.kind, next.maneuver.exit, next.maneuver.angle, d, title + radar, next.then?.title(),
                        (f.remainingM / 100).roundToInt() * 100, f.remainingS?.let { (it + 30) / 60 * 60 },
                        next.maneuver.title(), fol.nav.destName, road))
            }
            return followCard(fol, fresh, recText)
        }
        if (t == null) return recText?.let { Card(it, if (fresh == null) "Sin señal GPS" else "Sin destino", null) }
        if (fresh == null) return Card(t.name, listOfNotNull("Sin señal GPS", recText).joinToString(" · "), null)
        val d = Geo.distanceM(fresh.latitude, fresh.longitude, t.lat, t.lon)
        val b = Direction.bearingDeg(fresh.latitude, fresh.longitude, t.lat, t.lon)
        // En marcha, a qué mano queda; parado, el rumbo (el mapa va con el norte arriba).
        val heading = fresh.travelHeading(2f)
        // Cifras redondeadas para no rehacer la tarjeta a cada metro.
        val shown = if (d < 1000) (d / 10).roundToInt() * 10.0 else d
        val text = when {
            d < 25 -> "Has llegado"
            heading != null -> "${Geo.formatDistance(shown)} al ${Direction.cardinal(b)} · ${Direction.relative(b, heading.toDouble())}"
            else -> Direction.describe(shown, b)
        }
        val arrow = ((Direction.norm(b - (heading ?: 0f)) / 15).roundToInt() * 15) % 360
        return Card(t.name, listOfNotNull(text, recText).joinToString(" · "), arrow.takeIf { d >= 25 })
    }

    /** El track que se sigue: lo que queda o, fuera de él, hacia dónde volver (con flecha). */
    private fun followCard(fol: FollowState, fresh: android.location.Location?, recText: String?): Card {
        val f = fol.fix
        if (fresh == null || f == null) return Card(fol.name, listOfNotNull("Sin señal GPS", recText).joinToString(" · "), null)
        val away = f.status == FollowStatus.OFF_TRACK || f.status == FollowStatus.APPROACHING
        val title = if (f.status == FollowStatus.OFF_TRACK) "Fuera del track" else fol.name
        // Cifras redondeadas (a 100 m lo que queda, a 10 m lo de volver) para no rehacer la tarjeta a cada paso.
        val text = if (away) {
            val d = (f.match.offM / 10).roundToInt() * 10.0
            "${Geo.formatDistance(d)} al ${Direction.cardinal(f.bearingToTrack)}"
        } else Following.summary(fol.copy(fix = f.copy(remainingM = (f.remainingM / 100).roundToInt() * 100.0)))
        val heading = fresh.travelHeading(2f)
        val arrow = if (away) ((Direction.norm(f.bearingToTrack - (heading ?: 0f)) / 15).roundToInt() * 15) % 360 else null
        return Card(title, listOfNotNull(text, recText).joinToString(" · "), arrow)
    }

    override fun onGetTemplate(): Template {
        // Lo de ahora, no lo último que vio la pantalla: mientras se eligía la ruta (otra pantalla encima)
        // ésta no se entera, y al volver la plantilla se pedía con los botones de antes (sin la X).
        Following.state.value.let { following = it != null; navigating = it?.nav != null }
        recording = Recording.state.value.active
        val strip = ActionStrip.Builder()
            .addAction(icon(R.drawable.car_layers) { screenManager.push(MapSettingsCarScreen(carContext, renderer)) })
            .addAction(icon(R.drawable.car_search) { screenManager.push(PointsCarScreen(carContext) { w -> routeTo(w) }) })
            // Con una ruta o un track en marcha, este botón es el de pararlo (guardar un punto conduciendo es lo de menos).
            .addAction(if (following) icon(R.drawable.car_close, CarColor.RED) { Following.stop(carContext) }
                else icon(R.drawable.car_add_place) { savePoint() })
            // Yendo por una ruta, el botón de las dos flechas (otras rutas desde aquí) en vez del de grabar.
            .addAction(if (navigating) icon(R.drawable.car_alt_route) { otherRoutes() }
                else icon(if (recording) R.drawable.car_stop else R.drawable.car_record,
                    if (recording) CarColor.RED else CarColor.DEFAULT) { toggleRecording() })
            .build()
        val mapStrip = ActionStrip.Builder()
            .addAction(Action.PAN)
            .addAction(icon(R.drawable.car_zoom_in) { renderer.zoomBy(1.0) })
            .addAction(icon(R.drawable.car_zoom_out) { renderer.zoomBy(-1.0) })
            .addAction(icon(R.drawable.car_my_location, if (renderer.follow) CarColor.BLUE else CarColor.DEFAULT) { renderer.follow = true })
            .build()
        val b = NavigationTemplate.Builder()
            .setActionStrip(strip)
            .setMapActionStrip(mapStrip)
            .setPanModeListener { panning -> if (panning) renderer.userMovedMap() }
        // La tarjeta de la maniobra o del destino ya no va en la plantilla (la de Android Auto, grande,
        // opaca y con una esquina negra): la pinta el mapa (ManeuverOverlay, vía panelFor).
        return b.build()
    }

    /** Lo que enseña la tarjeta del mapa para [c]. */
    private fun panelFor(c: Card?): ManeuverOverlay.Panel? {
        c ?: return null
        val s = c.step ?: return ManeuverOverlay.Panel(c.arrowDeg?.let { arrow(it) }, c.title, c.text.ifBlank { null }, null)
        val dist = if (s.distanceM >= 1000) Geo.formatDistance(s.distanceM.toDouble()) else "${s.distanceM} m"
        // Debajo, como en los navegadores: hora de llegada, minutos y kilómetros que quedan.
        val left = Geo.formatDistance(s.remainingM.toDouble())
        val small = s.remainingS?.let { secs ->
            val at = java.time.LocalTime.now().plusSeconds(secs).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
            val min = (secs / 60).toInt()
            val t = if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min"
            "$at · $t · $left"
        } ?: "Quedan $left"
        return ManeuverOverlay.Panel(icons.getOrPut(s.kind to s.angle) { maneuverIcon(s.kind, s.angle) }, dist, s.cue, small)
    }

    /** Los dibujos de maniobra ya hechos (se piden a cada posición). */
    private val icons = HashMap<Pair<MKind, Int>, Bitmap>()

    private var lastTrip: Any? = null
    private var lastTripAt = 0L

    /**
     * La maniobra siguiente y lo que queda, para lo que el coche pinta por su cuenta: el head-up
     * (la flecha y la distancia en el parabrisas), el cuadro de instrumentos y la barra de Android Auto
     * cuando se ve otra app. Antes no se mandaba nada y esas pantallas se quedaban vacías. Como mucho
     * una vez por segundo si sólo cambia la distancia.
     */
    private fun sendTrip(c: Card?, fol: FollowState?) {
        val s = c?.step
        val rerouting = fol?.nav?.rerouting == true
        // Sin maniobra que enseñar, «cargando» (el head-up se queda en blanco) sólo al empezar y mientras se
        // recalcula de verdad; si no (fuera de la ruta esperando a recalcular, justo tras la ruta nueva antes
        // de la primera posición), se queda la última que se mandó. Bruno, 3-dic-2026: «me desapareció
        // durante un tiempo las indicaciones en el HUD».
        if (s == null && !rerouting && lastTrip != null) return
        val key: Any = s ?: if (rerouting) "recalculando" else "esperando"
        val now = SystemClock.elapsedRealtime()
        val sameManeuver = (lastTrip as? StepCard)?.let { it.kind == s?.kind && it.name == s.name } == true
        if (key == lastTrip || (sameManeuver && now - lastTripAt < 1000)) return
        lastTrip = key; lastTripAt = now
        val trip = Trip.Builder()
        if (s == null) {
            // Recalculando, fuera de la ruta o sin GPS: el coche enseña que está cargando.
            trip.setLoading(true)
            fol?.nav?.let { trip.addDestination(Destination.Builder().setName(it.destName).build(),
                TravelEstimate.Builder(carDistance(0), ZonedDateTime.now()).build()) }
        } else {
            val at = ZonedDateTime.now()
            val left = s.remainingS
            // Hasta la maniobra, la parte proporcional del tiempo que queda.
            val toStep = left?.let { if (s.remainingM > 0) it * s.distanceM / s.remainingM else 0L }
            val stepEst = TravelEstimate.Builder(carDistance(s.distanceM), at.plusSeconds(toStep ?: 0))
                .apply { toStep?.let { setRemainingTimeSeconds(it) } }.build()
            val destEst = TravelEstimate.Builder(carDistance(s.remainingM), at.plusSeconds(left ?: 0))
                .apply { left?.let { setRemainingTimeSeconds(it) } }.build()
            trip.addStep(step(s.kind, s.exit, s.angle, s.name, s.road), stepEst)
                .addDestination(Destination.Builder().setName(s.destName).build(), destEst)
        }
        runCatching { nav.updateTrip(trip.build()) }
    }

    private fun carDistance(m: Int): Distance =
        if (m >= 1000) Distance.create(m / 1000.0, Distance.UNIT_KILOMETERS_P1) else Distance.create(m.toDouble(), Distance.UNIT_METERS)

    private fun step(kind: MKind, exit: Int, angle: Int, cue: String, road: String?): Step {
        val type = when (kind) {
            MKind.LEFT -> Maneuver.TYPE_TURN_NORMAL_LEFT
            MKind.RIGHT -> Maneuver.TYPE_TURN_NORMAL_RIGHT
            MKind.SLIGHT_LEFT -> Maneuver.TYPE_TURN_SLIGHT_LEFT
            MKind.SLIGHT_RIGHT -> Maneuver.TYPE_TURN_SLIGHT_RIGHT
            MKind.SHARP_LEFT -> Maneuver.TYPE_TURN_SHARP_LEFT
            MKind.SHARP_RIGHT -> Maneuver.TYPE_TURN_SHARP_RIGHT
            MKind.KEEP_LEFT -> Maneuver.TYPE_KEEP_LEFT
            MKind.KEEP_RIGHT -> Maneuver.TYPE_KEEP_RIGHT
            MKind.EXIT_LEFT -> Maneuver.TYPE_OFF_RAMP_NORMAL_LEFT
            MKind.EXIT_RIGHT -> Maneuver.TYPE_OFF_RAMP_NORMAL_RIGHT
            MKind.UTURN_LEFT, MKind.UTURN -> Maneuver.TYPE_U_TURN_LEFT
            MKind.UTURN_RIGHT -> Maneuver.TYPE_U_TURN_RIGHT
            // En España las rotondas se recorren en sentido contrario a las agujas del reloj.
            MKind.ROUNDABOUT -> Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW
            MKind.ROUNDABOUT_LEFT -> Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CW
            MKind.END -> Maneuver.TYPE_DESTINATION
            else -> Maneuver.TYPE_STRAIGHT
        }
        val m = Maneuver.Builder(type)
            .setIcon(CarIcon.Builder(IconCompat.createWithBitmap(icons.getOrPut(kind to angle) { maneuverIcon(kind, angle) })).build())
        if (type == Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW || type == Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CW)
            m.setRoundaboutExitNumber(kotlin.math.abs(exit).coerceAtLeast(1))
        // La calle siempre que se sabe: si no se manda, el coche se queda con la que puso él al principio.
        // Va aparte (`road`): el coche ya escribe «Gira a la derecha por …» él solo.
        return Step.Builder(cue).setManeuver(m.build())
            .apply { road?.let { setRoad(it) } }.build()
    }

    private fun icon(res: Int, tint: CarColor = CarColor.DEFAULT, onClick: () -> Unit) = Action.Builder()
        .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, res)).setTint(tint).build())
        .setOnClickListener(onClick)
        .build()

    private fun savePoint() {
        val loc = Gps.position.value?.takeIf { Gps.isFresh(it) }
        if (loc == null) { CarToast.makeText(carContext, "Sin señal GPS", CarToast.LENGTH_SHORT).show(); return }
        val w = Waypoints.add(Waypoints.nextName(), loc.latitude, loc.longitude, loc.altitudeMsl())
        CarToast.makeText(carContext, "Guardado «${w.name}» (se renombra en el móvil)", CarToast.LENGTH_LONG).show()
    }

    /**
     * Ir a un punto desde el coche: ruta en coche con BRouter desde donde estás, y a guiar. Si faltan
     * los datos de la zona se bajan (con red); si no se puede, o no hay ruta, se indica la dirección en
     * línea recta como último recurso.
     */
    private fun routeTo(w: es.altamirano.gps.core.Waypoint) {
        // Sin señal (en el garaje), desde la última posición conocida, la bola gris.
        val here = Gps.routeStart(carContext)
        if (here == null) { beeline(w, "Sin señal GPS: te indico la dirección cuando la haya"); return }
        val fresh = Gps.isFresh(here)
        val heading = if (fresh) here.travelHeading(1f) else null
        CarToast.makeText(carContext, if (fresh) "Calculando la ruta a «${w.name}»…"
            else "Sin señal GPS: ruta a «${w.name}» desde donde se te vio por última vez", CarToast.LENGTH_LONG).show()
        lifecycleScope.launch {
            val from = here.latitude to here.longitude
            var r = Routing.route(carContext, from, w.lat to w.lon, TravelMode.CAR, heading)
            if (r is Routing.Result.MissingTiles) {
                if (!Tiles.canUseNetwork(carContext)) { beeline(w, "Faltan los datos de rutas de esta zona y no hay red: te indico la dirección"); return@launch }
                CarToast.makeText(carContext, "Bajando los datos de rutas de la zona…", CarToast.LENGTH_LONG).show()
                for (name in r.tiles) {
                    Routing.download(carContext, name) { _, _ -> }?.let { beeline(w, "$it. Te indico la dirección"); return@launch }
                }
                r = Routing.route(carContext, from, w.lat to w.lon, TravelMode.CAR, heading)
            }
            when (r) {
                is Routing.Result.Ok -> {
                    Waypoints.setTarget(null)
                    // Como Waze: todas las rutas posibles en el mapa, a elegir; «Empezar» va por la elegida.
                    RoutePreview.show(carContext, r.route, w.name, w.lat, w.lon, TravelMode.CAR, from, heading)
                    screenManager.push(RouteChoiceCarScreen(carContext))
                }
                is Routing.Result.Failed -> beeline(w, "${r.message}: te indico la dirección")
                is Routing.Result.MissingTiles -> beeline(w, "Faltan los datos de rutas de esta zona: te indico la dirección")
            }
        }
    }

    /** Las otras rutas posibles desde donde estás hasta el mismo destino. */
    private fun otherRoutes() {
        CarToast.makeText(carContext, "Buscando rutas…", CarToast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val err = RoutePreview.fromNavigation(carContext)
            if (err != null) CarToast.makeText(carContext, err, CarToast.LENGTH_LONG).show()
            else screenManager.push(RouteChoiceCarScreen(carContext))
        }
    }

    /** El último recurso: «ir hacia aquí» con la flecha en línea recta. */
    private fun beeline(w: es.altamirano.gps.core.Waypoint, why: String) {
        Waypoints.setTarget(w)
        CarToast.makeText(carContext, why, CarToast.LENGTH_LONG).show()
    }

    private fun toggleRecording() {
        if (recording) { Recording.stop(carContext); return }
        // Arrancar un servicio en primer plano puede no estar permitido si la app no está a la vista en el móvil.
        runCatching { Recording.start(carContext) }.onFailure {
            CarToast.makeText(carContext, "No se pudo empezar a grabar: empieza desde el móvil", CarToast.LENGTH_LONG).show()
        }
    }

    /** La flecha de la tarjeta, girada hacia el destino (blanca: va sobre el fondo naranja). */
    private fun arrow(deg: Int): Bitmap {
        val s = 128
        val bmp = createBitmap(s, s)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE }
        val path = Path().apply {
            moveTo(s / 2f, s * 0.08f); lineTo(s * 0.82f, s * 0.9f); lineTo(s / 2f, s * 0.72f); lineTo(s * 0.18f, s * 0.9f); close()
        }
        c.rotate(deg.toFloat(), s / 2f, s / 2f)
        c.drawPath(path, p)
        return bmp
    }

    /**
     * El dibujo de la maniobra como en los navegadores: un tallo que sube desde abajo y se dobla hacia
     * donde gira la calle, con la punta al final; la rotonda con su anillo; el destino, una bandera.
     * El lado sale del tipo de maniobra y la cuánto gira, del ángulo de BRouter (si es razonable).
     * Antes era una flecha suelta girada, que parecía el cursor de posición.
     */
    private fun maneuverIcon(kind: MKind, angle: Int): Bitmap {
        val s = 128f
        val bmp = createBitmap(s.toInt(), s.toInt())
        val c = Canvas(bmp)
        val w = s * 0.13f
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE; style = Paint.Style.STROKE; strokeWidth = w
            strokeCap = Paint.Cap.BUTT; strokeJoin = Paint.Join.ROUND
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE }
        val side = kind.side
        val typical = when (kind) {
            MKind.SLIGHT_LEFT, MKind.SLIGHT_RIGHT -> 40
            MKind.SHARP_LEFT, MKind.SHARP_RIGHT -> 135
            MKind.KEEP_LEFT, MKind.KEEP_RIGHT -> 25
            MKind.EXIT_LEFT, MKind.EXIT_RIGHT -> 45
            else -> 90
        }
        val a = kotlin.math.abs(angle)
        // Cuánto se dobla: el ángulo real dentro de lo que corresponde al tipo, para que «ligeramente» no parezca un giro cerrado.
        val bend = side * (if (a in 1..180) a.coerceIn(typical - 25, typical + 30) else typical).coerceIn(15, 160)
        /** La punta: un triángulo en (x, y) mirando a [deg] (0 = arriba, positivo a la derecha). */
        fun head(x: Float, y: Float, deg: Float) {
            val r = Math.toRadians(deg.toDouble())
            val ux = kotlin.math.sin(r).toFloat(); val uy = -kotlin.math.cos(r).toFloat()
            val len = s * 0.21f; val half = s * 0.18f
            c.drawPath(Path().apply {
                moveTo(x + ux * len, y + uy * len)
                lineTo(x - uy * half, y + ux * half)
                lineTo(x + uy * half, y - ux * half)
                close()
            }, fill)
        }
        when (kind) {
            MKind.END -> {
                // Bandera: mástil y banderín.
                c.drawLine(s * 0.32f, s * 0.92f, s * 0.32f, s * 0.12f, stroke)
                c.drawPath(Path().apply { moveTo(s * 0.32f, s * 0.12f); lineTo(s * 0.82f, s * 0.28f); lineTo(s * 0.32f, s * 0.46f); close() }, fill)
            }
            MKind.UTURN, MKind.UTURN_LEFT, MKind.UTURN_RIGHT -> {
                val dir = if (side == 0) -1 else side
                val x0 = s / 2 - dir * s * 0.16f; val x1 = s / 2 + dir * s * 0.16f
                c.drawPath(Path().apply {
                    moveTo(x0, s * 0.92f); lineTo(x0, s * 0.42f)
                    arcTo(android.graphics.RectF(minOf(x0, x1), s * 0.26f, maxOf(x0, x1), s * 0.58f), if (dir > 0) 180f else 0f, dir * 180f)
                    lineTo(x1, s * 0.56f)
                }, stroke)
                head(x1, s * 0.56f, 180f)
            }
            MKind.ROUNDABOUT, MKind.ROUNDABOUT_LEFT -> {
                // Como en los navegadores: el anillo fino, la entrada desde abajo, el tramo que se recorre
                // por dentro (en España, en sentido antihorario: por la derecha) y la salida con la punta.
                val cx = s / 2; val cy = s * 0.52f; val rr = s * 0.17f
                val ring = Paint(stroke).apply { strokeWidth = w * 0.6f; alpha = 140 }
                c.drawCircle(cx, cy, rr, ring)
                val ccw = kind == MKind.ROUNDABOUT
                // Sin ángulo, la salida «recta», que es lo más común.
                val out = es.altamirano.gps.core.Maneuver(0, kind, angle = angle).roundaboutExitDeg() ?: 0
                // Grados como en `head` (0 arriba, positivo a la derecha); la entrada está abajo (180).
                var sweep = if (ccw) (180 - out) % 360 else (out - 180) % 360
                if (sweep <= 0) sweep += 360
                val r = Math.toRadians(out.toDouble())
                val ux = kotlin.math.sin(r).toFloat(); val uy = -kotlin.math.cos(r).toFloat()
                val ex = cx + ux * s * 0.36f; val ey = cy + uy * s * 0.36f
                c.drawPath(Path().apply {
                    moveTo(cx, s * 0.97f); lineTo(cx, cy + rr)
                    // En Android los ángulos van desde la derecha y en sentido horario: abajo es 90.
                    arcTo(android.graphics.RectF(cx - rr, cy - rr, cx + rr, cy + rr), 90f, if (ccw) -sweep.toFloat() else sweep.toFloat())
                    lineTo(ex - ux * s * 0.1f, ey - uy * s * 0.1f)
                }, stroke)
                head(ex - ux * s * 0.1f, ey - uy * s * 0.1f, out.toFloat())
            }
            else -> if (side == 0) {
                c.drawLine(s / 2, s * 0.95f, s / 2, s * 0.32f, stroke)
                head(s / 2, s * 0.32f, 0f)
            } else {
                // Tallo desde abajo (algo hacia el lado contrario, para que quepa el brazo) y brazo doblado.
                // En un giro cerrado el codo va más arriba y más al lado contrario: el brazo baja y tiene que caber.
                val sharp = kotlin.math.abs(bend) > 100
                val px = s / 2 - side * s * (if (sharp) 0.2f else 0.12f); val py = s * (if (sharp) 0.36f else 0.56f)
                val r = Math.toRadians(bend.toDouble())
                val ux = kotlin.math.sin(r).toFloat(); val uy = -kotlin.math.cos(r).toFloat()
                val arm = s * 0.26f
                val ex = px + ux * arm; val ey = py + uy * arm
                c.drawPath(Path().apply { moveTo(px, s * 0.95f); lineTo(px, py); lineTo(ex, ey) }, stroke)
                head(ex, ey, bend.toFloat())
            }
        }
        return bmp
    }

    private companion object { const val OWNER = "car" }
}

/** Los puntos, los más cerca primero (el coche limita cuántas filas se ven); tocar uno lo hace destino. */
class PointsCarScreen(car: CarContext, private val onPick: (es.altamirano.gps.core.Waypoint) -> Unit) : Screen(car) {
    @Suppress("DEPRECATION") // setTitle/setHeaderAction: Header pide un Android Auto más nuevo.
    override fun onGetTemplate(): Template {
        val limit = runCatching {
            carContext.getCarService(ConstraintManager::class.java).getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        }.getOrDefault(6)
        val loc = Gps.position.value?.takeIf { Gps.isFresh(it) }
        val target = Waypoints.target.value
        val list = ItemList.Builder().setNoItemsMessage("No hay puntos guardados")
        var n = 0
        // Lo que esté en marcha, lo primero: pararlo.
        Following.state.value?.let { st ->
            list.addItem(Row.Builder().setTitle(if (st.nav != null) "Parar la ruta a «${st.nav.destName}»" else "Dejar de seguir «${st.name}»")
                .setOnClickListener { Following.stop(carContext); screenManager.pop() }.build())
            n++
        }
        if (target != null) {
            list.addItem(Row.Builder().setTitle("Dejar de ir a «${target.name}»").setOnClickListener {
                Waypoints.setTarget(null); screenManager.pop()
            }.build())
            n++
        }
        // Buscar cualquier sitio (no sólo los puntos guardados) y llevar allí la ruta.
        list.addItem(Row.Builder().setTitle("Buscar un sitio…").addText("Dirección, pueblo, negocio, monte…")
            .setImage(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.car_search)).build())
            .setOnClickListener { screenManager.push(PlaceSearchCarScreen(carContext) { p -> onPick(p.toWaypoint()) }) }.build())
        n++
        val sorted = if (loc == null) Waypoints.list.value.sortedBy { it.name.lowercase() }
            else Waypoints.list.value.sortedBy { Geo.distanceM(loc.latitude, loc.longitude, it.lat, it.lon) }
        for (w in sorted.take((limit - n).coerceAtLeast(0))) {
            val row = Row.Builder().setTitle(w.name)
                .setImage(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.car_place))
                    .setTint(CarColor.createCustom((if (w.id == target?.id) MapColors.target else MapColors.waypoint).toArgb(),
                        (if (w.id == target?.id) MapColors.target else MapColors.waypoint).toArgb())).build())
                // Tocar un punto: ruta en coche hasta él (lo calcula la pantalla del mapa, que sigue viva).
                .setOnClickListener { screenManager.pop(); onPick(w) }
            if (loc != null) row.addText(Direction.describe(Geo.distanceM(loc.latitude, loc.longitude, w.lat, w.lon),
                Direction.bearingDeg(loc.latitude, loc.longitude, w.lat, w.lon)))
            list.addItem(row.build())
        }
        // Los ajustes de radares, aquí: en el mapa no caben más botones (la plantilla deja cuatro y cuatro).
        val strip = androidx.car.app.model.ActionStrip.Builder().addAction(Action.Builder()
            .setIcon(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.car_settings)).build())
            .setOnClickListener { screenManager.push(RadarSettingsCarScreen(carContext)) }.build()).build()
        return ListTemplate.Builder().setTitle("Puntos").setHeaderAction(Action.BACK).setActionStrip(strip).setSingleList(list.build()).build()
    }
}
