package es.altamirano.gps.car

import android.app.Presentation
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.location.Location
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import es.altamirano.gps.core.MapStyle
import es.altamirano.gps.core.TrackPoint
import es.altamirano.gps.core.Waypoint
import es.altamirano.gps.data.FollowState
import es.altamirano.gps.data.Gps
import es.altamirano.gps.data.Prefs
import es.altamirano.gps.data.RoutePreviewState
import es.altamirano.gps.map.GpsLayers
import es.altamirano.gps.map.MapStyles
import es.altamirano.gps.data.Tiles
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.round

/**
 * El mapa de la pantalla del coche, con MapLibre: de serie el **callejero vectorial del IGN** (los
 * nombres de las calles siguen derechos al girar con la marcha; con las imágenes del antiguo IGN Base
 * giraban y quedaban del revés: Bruno, 27-nov-2026) y, con el botón de capas, el topográfico, el
 * satélite y el híbrido (la ortofoto con los nombres del vectorial).
 *
 * Android Auto da una `Surface`; en ella se crea una pantalla virtual y, encima, un `Presentation`
 * con el `MapView` (en modo `TextureView`) y una vista ([Hud]) con la velocidad, la tarjeta de la
 * maniobra y la atribución. Lo de la app (ruta, puntos, radares, posición) son capas de [GpsLayers],
 * las mismas que en el móvil.
 *
 * Zoom: MapLibre cuenta con teselas de 512; [Prefs.carZoom] guarda el de siempre (teselas de 256), uno más.
 *
 * [cluster]: el del cuadro de instrumentos. Esa pantalla se refresca muy despacio (Bruno, 30-nov-2026:
 * «se ve físicamente una línea que baja»): con la cámara animada (60 imágenes por segundo) se veía el
 * barrido sin parar. En la 0.34.2 la cámara saltaba una vez por posición (una por segundo), pero en
 * carretera eso son 30 m de golpe (Bruno, 1-dic-2026: «demasiado brusca en cuanto la velocidad es un
 * poco alta, va dando muchos tirones»). Ahora, a medio camino: la cámara y la flecha avanzan
 * [CLUSTER_STEP_MS] a [CLUSTER_STEP_MS] (10 veces por segundo) a donde debe ir el coche según la última
 * posición, su velocidad y su rumbo ([glide]), sin animación entre medias; MapLibre pinta como mucho
 * [CLUSTER_FPS] veces por segundo. Lo que la estimación se desvía de cada posición nueva no se salta de
 * golpe: se reparte en el segundo siguiente ([offLat], [offLon]); en la 0.34.4 se saltaba, y también la
 * flecha al llegar la posición, antes que la cámara (Bruno, 1-dic-2026: «se mueve a tirones aún»). Sin velocidad: el cuadro ya la marca y el área visible que da el
 * coche allí la dejaba en medio de la pantalla.
 */
class CarMapRenderer(private val ctx: Context, private val dark: Boolean, private val cluster: Boolean = false) : SurfaceCallback {
    private val prefs = Prefs(ctx)
    private var display: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var mapView: MapView? = null
    private var map: MapLibreMap? = null
    private var hud: Hud? = null
    private var layers: GpsLayers? = null
    private var size = 0 to 0
    private var visible: Rect? = null
    private var density = 1f

    private var style: MapStyle = MapStyle.fromKey(prefs.carStyle.let { if (it == "vector") MapStyle.BASE.key else it })
    private var location: Location? = null
    private var points: List<Waypoint> = emptyList()
    private var target: Waypoint? = null
    private var track: List<TrackPoint> = emptyList()
    private var following: FollowState? = null
    private var preview: RoutePreviewState? = null
    private var panel: ManeuverOverlay.Panel? = null

    private var zoom = prefs.carZoom - 1
    private var bearing = 0.0
    /** [bearing] sale de la marcha de verdad (no es el norte de serie ni el de la vista previa). */
    private var bearingKnown = false
    /** El rumbo de antes de la vista previa de rutas (que encuadra con el norte arriba), para volver a él. */
    private var bearingBeforePreview: Double? = null

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val resumeFollow = Runnable { follow = true }
    private val glider = object : Runnable {
        override fun run() { glide(); main.postDelayed(this, CLUSTER_STEP_MS) }
    }
    /** La última cámara puesta por [glide]: parado no se repinta la misma imagen. */
    private var lastGlide: CameraPosition? = null
    private var glidedFrom: Location? = null
    /** Dónde pintó [glide] la flecha la última vez (la que se usa al llegar una posición nueva). */
    private var shown: Location? = null
    /** Lo que falta por corregir (grados) entre lo pintado y lo estimado desde la última posición. */
    private var offLat = 0.0
    private var offLon = 0.0

    /** Seguir la posición: se quita al mover el mapa (el modo mover del coche) y vuelve sola a los 15 s. */
    var follow = true
        set(v) {
            val changed = field != v; field = v
            main.removeCallbacks(resumeFollow)
            if (v) recenter(animate = false) else main.postDelayed(resumeFollow, RESUME_FOLLOW_MS)
            if (changed) onFollowChanged?.invoke()
        }
    var onFollowChanged: (() -> Unit)? = null

    fun userMovedMap() { follow = false; main.removeCallbacks(resumeFollow); main.postDelayed(resumeFollow, RESUME_FOLLOW_MS) }

    /** El mapa que se ve ahora. */
    val currentStyle: MapStyle get() = style

    /** Cambia de mapa (desde la pantalla «Mapa» del coche). */
    fun setStyle(s: MapStyle) {
        if (s == style) return
        style = s
        prefs.carStyle = s.key
        map?.let { m -> loadStyle(m) }
        styleChanges.value++
    }

    /** Vuelve a leer el mapa elegido (el del cuadro de instrumentos sigue al de la pantalla principal). */
    fun reloadStyleFromPrefs() = setStyle(MapStyle.fromKey(prefs.carStyle.let { if (it == "vector") MapStyle.BASE.key else it }))

    private fun loadStyle(m: MapLibreMap) {
        m.setMaxZoomPreference(style.viewMaxZoom - 1.0)
        MapStyles.apply(m, style, layers) { st ->
            if (map !== m) return@apply
            legibleStreets(st)
            layers?.install(st)
            redraw()
            recenter(animate = false)
        }
    }

    /**
     * Los nombres de las calles del callejero, para leerlos de reojo: el CNIG los pinta en gris (#565656)
     * a 9-11 px con un borde blanco fino, pensado para mirarlo de cerca (Bruno, 30-nov-2026: «el texto de
     * las calles, que es pequeño, se ve menos porque es gris sobre gris»). En el coche, casi negros, en
     * negrita, más grandes y con más borde.
     */
    private fun legibleStreets(st: Style) {
        val l = st.getLayer(STREET_NAMES) as? SymbolLayer ?: return
        val z = Expression.zoom()
        l.setProperties(
            PropertyFactory.textSize(Expression.interpolate(
                Expression.linear(), z,
                Expression.stop(14, 12f),
                Expression.stop(16, 14f),
                Expression.stop(18, 17f))),
            PropertyFactory.textFont(arrayOf("Noto Sans Bold")),
            PropertyFactory.textColor(0xFF1A1A1A.toInt()),
            PropertyFactory.textHaloColor(android.graphics.Color.WHITE),
            PropertyFactory.textHaloWidth(1.8f),
        )
    }

    override fun onSurfaceAvailable(container: SurfaceContainer) {
        val surface = container.surface ?: return
        release()
        size = container.width to container.height
        density = container.dpi / 160f
        val vd = ctx.getSystemService(DisplayManager::class.java).createVirtualDisplay("IGN GPS", container.width, container.height,
            container.dpi, surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)
        display = vd
        val p = Presentation(ctx, vd.display)
        Tiles.ensureMapLibre(ctx)
        val start = location?.let { LatLng(it.latitude, it.longitude) }
            ?: prefs.last?.let { LatLng(it.first, it.second) } ?: LatLng(40.2, -3.7)
        val opts = MapLibreMapOptions.createFromAttributes(p.context)
            // TextureView: se compone como una vista más dentro del Presentation, debajo del Hud.
            .textureMode(true)
            .compassEnabled(false).logoEnabled(false).attributionEnabled(false)
            .camera(CameraPosition.Builder().target(start).zoom(zoom).build())
        val mv = MapView(p.context, opts)
        mv.onCreate(null)
        if (cluster) { mv.setMaximumFps(CLUSTER_FPS); main.removeCallbacks(glider); main.postDelayed(glider, CLUSTER_STEP_MS) }
        val h = Hud(p.context, density).also { it.area = visible; it.maneuver.panel = panel }
        val frame = FrameLayout(p.context)
        frame.addView(mv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame.addView(h, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        p.setContentView(frame)
        p.show()
        mv.onStart(); mv.onResume()
        presentation = p; mapView = mv; hud = h
        layers = GpsLayers(ctx, density, car = true, dark = dark)
        mv.getMapAsync { m ->
            if (mapView !== mv) return@getMapAsync
            map = m
            // Los gestos los manda el coche (onScroll/onScale), no la pantalla virtual.
            m.uiSettings.setAllGesturesEnabled(false)
            m.setMinZoomPreference(MIN_ZOOM)
            loadStyle(m)
        }
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        visible = visibleArea
        hud?.area = visibleArea
        hud?.invalidate()
        recenter(animate = false)
    }

    override fun onSurfaceDestroyed(container: SurfaceContainer) = release()

    override fun onScroll(distanceX: Float, distanceY: Float) {
        val m = map ?: return
        userMovedMap()
        m.scrollBy(-distanceX, -distanceY)
    }

    /**
     * Doble toque: el coche manda un factor fijo (2); pellizco: muchos factores pequeños seguidos (el cambio
     * desde el anterior). Se suman al zoom pedido ([zoom]), no al de la cámara: antes cada paso partía del
     * zoom a medio animar y lanzaba otra animación que el siguiente cortaba, y el pellizco casi no hacía
     * nada (Bruno: «se mueve extremadamente despacio»). El pellizco se aplica en el acto, sin animar.
     */
    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        val pinch = abs(scaleFactor - 2f) > 0.01f
        setZoom(zoom + ln(scaleFactor.toDouble()) / ln(2.0), animate = !pinch)
    }

    fun zoomBy(delta: Double) = setZoom(round(zoom + delta))

    private fun setZoom(z: Double, animate: Boolean = true) {
        zoom = z.coerceIn(MIN_ZOOM, style.viewMaxZoom - 1.0)
        prefs.carZoom = zoom + 1
        val m = map ?: return
        if (follow) recenter(animate = animate)
        else if (animate) m.easeCamera(CameraUpdateFactory.zoomTo(zoom), 250)
        else m.moveCamera(CameraUpdateFactory.zoomTo(zoom))
    }

    fun radarsChanged() = layers?.reloadRadars()

    fun update(location: Location?, points: List<Waypoint>, target: Waypoint?, track: List<TrackPoint>, following: FollowState?) {
        this.location = location; this.points = points; this.target = target; this.track = track; this.following = following
        // La última posición con señal, guardada también desde el coche (cada 50 m: al aparcar queda casi
        // donde el coche): es la bola gris y el punto de salida de una ruta si al arrancar no hay señal.
        location?.takeIf { Gps.isFresh(it) }?.let { loc ->
            val last = prefs.last
            if (last == null || es.altamirano.gps.core.Geo.distanceM(last.first, last.second, loc.latitude, loc.longitude) > 50)
                prefs.last = loc.latitude to loc.longitude
        }
        redraw()
        // En el cuadro mueve la cámara [glide], a su ritmo.
        if (follow && !cluster) recenter(animate = true)
    }

    /**
     * Dónde va el coche ahora según la última posición: lo que ha avanzado desde entonces a su velocidad
     * y con su rumbo (como mucho [MAX_AHEAD_S] s: sin posiciones nuevas, se para). Parado o sin rumbo, la
     * posición tal cual.
     */
    private fun ahead(loc: Location): Location {
        if (!loc.hasSpeed() || !loc.hasBearing() || loc.speed < HEADING_UP_MIN_SPEED) return loc
        val dt = ((android.os.SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1e9).coerceIn(0.0, MAX_AHEAD_S)
        val d = loc.speed * dt
        val b = Math.toRadians(loc.bearing.toDouble())
        return Location(loc).apply {
            latitude = loc.latitude + d * kotlin.math.cos(b) / 111_320.0
            longitude = loc.longitude + d * kotlin.math.sin(b) / (111_320.0 * kotlin.math.cos(Math.toRadians(loc.latitude)))
        }
    }

    /** Un paso del cuadro: la flecha y la cámara a donde va el coche ([ahead]). */
    private fun glide() {
        val loc = location?.takeIf { Gps.isFresh(it) } ?: return
        val raw = ahead(loc)
        val fresh = loc !== glidedFrom
        if (fresh) {
            // Posición nueva: se sigue desde donde estaba la flecha y la diferencia se va quitando.
            val prev = shown
            offLat = prev?.let { it.latitude - raw.latitude } ?: 0.0
            offLon = prev?.let { it.longitude - raw.longitude } ?: 0.0
            if (prev == null || es.altamirano.gps.core.Geo.distanceM(prev.latitude, prev.longitude, raw.latitude, raw.longitude) > MAX_BLEND_M) {
                offLat = 0.0; offLon = 0.0
            }
            glidedFrom = loc
        } else { offLat *= BLEND_KEEP; offLon *= BLEND_KEEP }
        val settled = kotlin.math.abs(offLat) < 2e-6 && kotlin.math.abs(offLon) < 2e-6
        if (settled) { offLat = 0.0; offLon = 0.0 }
        // Parado y sin nada que corregir, la flecha ya está donde toca: no se vuelve a pintar lo mismo.
        if (!fresh && raw === loc && settled && shown != null) return
        val at = if (settled) raw else Location(raw).apply { latitude = raw.latitude + offLat; longitude = raw.longitude + offLon }
        shown = at
        layers?.setPosition(at, prefs.last)
        if (follow) recenter(animate = false, at = at, turn = GLIDE_TURN)
    }

    private var lastPoints: Any? = null
    private var lastTrackSize = -1

    private fun redraw() {
        val l = layers ?: return
        // En el cuadro la flecha la mueve [glide] (con la cámara): aquí se deja donde estaba.
        l.setPosition(location?.let { if (cluster && Gps.isFresh(it)) shown ?: ahead(it) else it }, prefs.last)
        l.setFollow(following, location)
        if (track.size != lastTrackSize) { lastTrackSize = track.size; l.setRecording(track) }
        val pk = points to target?.id
        if (pk != lastPoints) { lastPoints = pk; l.setPoints(points, target) }
        hud?.let { h ->
            val s = location?.takeIf { Gps.isFresh(it) && it.hasSpeed() }
            h.speed.speedKmh = if (cluster) null else s?.let { kotlin.math.round(it.speed * 3.6f).toInt() }
            h.speed.limitKmh = following?.radar?.maxspeed
            h.invalidate()
        }
    }

    /**
     * Las rutas posibles: la elegida en azul con borde y las demás claras debajo. Al aparecer (o al
     * cambiar de elegida) se encuadra y se deja de seguir; al acabar, se sigue otra vez.
     */
    fun showPreview(st: RoutePreviewState?) {
        val was = preview
        preview = st
        layers?.setPreview(st)
        repaint()
        val selected = st?.current?.route?.points.orEmpty()
        val m = map
        if (was == null && st != null) bearingBeforePreview = bearing.takeIf { bearingKnown }
        if (m != null && selected.size > 1 && (was == null || was.selected != st?.selected)) {
            main.removeCallbacks(resumeFollow)
            if (follow) { follow = false; main.removeCallbacks(resumeFollow) }
            val b = LatLngBounds.Builder().apply { selected.forEach { include(LatLng(it.lat, it.lon)) } }.build()
            val r = visible ?: Rect(0, 0, size.first, size.second)
            val pad = (40 * density).toInt()
            bearing = 0.0
            m.easeCamera(CameraUpdateFactory.newLatLngBounds(b, 0.0, 0.0, r.left + pad, r.top + pad, size.first - r.right + pad, size.second - r.bottom + pad), 600)
        }
        if (st == null && was != null) {
            // Al acabar (empezar la ruta o cancelar) la vista previa había dejado el norte arriba y, parado, el
            // rumbo no se recupera hasta arrancar: mirando al sur, el mapa salía al revés (Bruno, 3-dic-2026).
            // Se vuelve al rumbo de antes o, si no se sabía, al de la salida de la ruta elegida.
            if (prefs.carHeadingUp) {
                bearing = bearingBeforePreview ?: startBearing(was.options.getOrNull(was.selected)?.route?.points.orEmpty()) ?: bearing
                bearingKnown = true
            }
            bearingBeforePreview = null
            follow = true
            recenter(animate = true)
        }
    }

    /**
     * Pide a MapLibre que vuelva a pintar. Cambiar sólo las líneas (las alternativas que llegan, quitar la
     * vista previa) sin mover la cámara no se veía en el coche hasta el siguiente movimiento (Bruno,
     * 4-dic-2026: las rutas salían al elegir una, no antes): con la lista encima no llegan posiciones que
     * repinten. El GeoJSON se procesa en otro hilo: otra vez un poco después, por si aún no estaba.
     */
    private fun repaint() {
        val m = map ?: return
        m.triggerRepaint()
        main.removeCallbacks(lateRepaint)
        main.postDelayed(lateRepaint, 300)
    }
    private val lateRepaint = Runnable { map?.triggerRepaint() }

    /** Hacia dónde sale la ruta: del primer punto al que queda a unos 30 m (null si es más corta). */
    private fun startBearing(points: List<TrackPoint>): Double? {
        val a = points.firstOrNull() ?: return null
        val b = points.firstOrNull { es.altamirano.gps.core.Geo.distanceM(a.lat, a.lon, it.lat, it.lon) >= 30 } ?: return null
        return es.altamirano.gps.core.Direction.bearingDeg(a.lat, a.lon, b.lat, b.lon)
    }

    /**
     * La cámara sobre la posición ([at], o la última). [turn]: cuánto se gira hacia el rumbo nuevo cada
     * vez (en el cuadro, con 5 pasos por segundo, menos que con uno).
     */
    private fun recenter(animate: Boolean, at: Location? = null, turn: Double = 0.6) {
        val m = map ?: return
        if (!follow) return
        val loc = at ?: location?.takeIf { Gps.isFresh(it) } ?: return
        // La dirección de la marcha hacia arriba: sólo en marcha (parado, el rumbo del GPS baila),
        // girando a medias hacia el nuevo para que no dé tirones.
        val headingUp = prefs.carHeadingUp
        if (!headingUp) bearing = 0.0
        else if (loc.hasBearing() && loc.hasSpeed() && loc.speed >= HEADING_UP_MIN_SPEED) {
            val diff = ((loc.bearing - bearing + 540.0) % 360.0) - 180.0
            bearing = (bearing + diff * turn + 360.0) % 360.0
            bearingKnown = true
        }
        // El coche en lo que no tapan los botones: en el centro con el norte arriba y, con la
        // dirección arriba, al 70 % del alto (más carretera por delante que por detrás).
        val r = visible ?: Rect(0, 0, size.first, size.second)
        val top = if (headingUp) r.top + r.height() * (2 * HEADING_UP_Y - 1) else r.top.toFloat()
        val pos = CameraPosition.Builder().target(LatLng(loc.latitude, loc.longitude)).zoom(zoom).bearing(bearing)
            .padding(r.left.toDouble(), top.toDouble(), (size.first - r.right).toDouble(), (size.second - r.bottom).toDouble())
            .build()
        if (cluster) { if (pos == lastGlide) return; lastGlide = pos }
        val u = CameraUpdateFactory.newCameraPosition(pos)
        // Una posición por segundo: la animación lineal de algo menos de un segundo la deja suave y al día.
        if (animate) m.easeCamera(u, 900, false) else m.moveCamera(u)
    }

    fun setHeadingUp(on: Boolean) {
        prefs.carHeadingUp = on
        if (!on) { bearing = 0.0; bearingKnown = false }
        recenter(animate = true)
    }

    fun setPanel(p: ManeuverOverlay.Panel?) {
        if (p == panel) return
        panel = p
        hud?.let { it.maneuver.panel = p; it.invalidate() }
    }

    fun release() {
        main.removeCallbacks(resumeFollow)
        main.removeCallbacks(glider)
        main.removeCallbacks(lateRepaint)
        lastGlide = null; glidedFrom = null; shown = null; offLat = 0.0; offLon = 0.0
        mapView?.let { mv -> runCatching { mv.onPause(); mv.onStop(); mv.onDestroy() } }
        presentation?.dismiss()
        display?.release()
        mapView = null; map = null; hud = null; layers = null; presentation = null; display = null
        lastPoints = null; lastTrackSize = -1
    }

    /** Lo que va encima del mapa, sin girar: velocidad, tarjeta de la maniobra y la atribución (CC-BY del IGN). */
    private class Hud(context: Context, private val d: Float) : View(context) {
        val speed = SpeedOverlay(d)
        val maneuver = ManeuverOverlay(d)
        var area: Rect? = null
            set(v) { field = v; speed.area = v; maneuver.area = v }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF37474F.toInt(); textSize = 10f * d; textAlign = Paint.Align.RIGHT
            setShadowLayer(2f * d, 0f, 0f, android.graphics.Color.WHITE)
        }

        override fun onDraw(c: Canvas) {
            speed.paint(c, width, height)
            maneuver.paint(c, width, height)
            val a = area ?: Rect(0, 0, width, height)
            c.drawText("© IGN", a.right - 8f * d, a.bottom - 6f * d, text)
        }
    }

    companion object {
        /** En el coche, los mapas que se pueden elegir: el callejero primero. */
        val CAR_STYLES = listOf(MapStyle.BASE, MapStyle.TOPO, MapStyle.ORTHO, MapStyle.HYBRID)
        /** Sube cada vez que se elige otro mapa (lo escucha el del cuadro de instrumentos). */
        val styleChanges = kotlinx.coroutines.flow.MutableStateFlow(0)
        private const val RESUME_FOLLOW_MS = 15_000L
        private const val HEADING_UP_MIN_SPEED = 2f
        private const val HEADING_UP_Y = 0.7f
        private const val MIN_ZOOM = 4.0
        private const val CLUSTER_FPS = 10
        /** Cada cuánto avanza la cámara del cuadro (ms). */
        private const val CLUSTER_STEP_MS = 100L
        /** Lo que se gira hacia el rumbo en cada paso del cuadro (en 10 pasos, 0,6, como con uno por segundo). */
        private const val GLIDE_TURN = 0.09
        /** Lo que queda de la corrección tras cada paso (en 10 pasos, un segundo, queda el 10 %). */
        private const val BLEND_KEEP = 0.8
        /** Más que esto entre lo pintado y la posición nueva es un salto de verdad (un túnel): se va directo. */
        private const val MAX_BLEND_M = 60.0
        /** Lo más que se adelanta la posición sin una nueva (s). */
        private const val MAX_AHEAD_S = 2.0
        /** Los nombres de las calles en el estilo vectorial del CNIG. */
        private const val STREET_NAMES = "via_urbana_lin-texto"
    }
}
