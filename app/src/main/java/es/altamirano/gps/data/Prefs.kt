package es.altamirano.gps.data

import android.content.Context
import android.content.SharedPreferences
import es.altamirano.gps.core.MapStyle
import es.altamirano.gps.core.PoiCategory

/** Lo que se recuerda entre sesiones (lo que en ZeroGPS es `maps.conf`). */
class Prefs(context: Context) {
    private val p: SharedPreferences = context.getSharedPreferences("gps", Context.MODE_PRIVATE)

    /** El mapa elegido. Se guarda con la clave de la 0.2 («layer»): sus valores siguen valiendo. */
    var style: MapStyle
        get() = MapStyle.fromKey(p.getString("layer", null))
        set(v) = p.edit().putString("layer", v.key).apply()

    /** Dónde se quedó el mapa: lat, lon, zoom. */
    var view: Triple<Double, Double, Double>?
        get() = p.getString("view", null)?.split(',')?.mapNotNull { it.toDoubleOrNull() }
            ?.takeIf { it.size == 3 }?.let { Triple(it[0], it[1], it[2]) }
        set(v) = p.edit().putString("view", v?.let { "${it.first},${it.second},${it.third}" }).apply()

    /** La última posición con fix, para pintarla en gris al abrir sin fix. */
    var last: Pair<Double, Double>?
        get() = p.getString("last", null)?.split(',')?.mapNotNull { it.toDoubleOrNull() }
            ?.takeIf { it.size == 2 }?.let { it[0] to it[1] }
        set(v) = p.edit().putString("last", v?.let { "${it.first},${it.second}" }).apply()

    /** Cuándo se miró por última vez si había cuadros de rutas nuevos (0: nunca). */
    var routeTilesChecked: Long
        get() = p.getLong("route_tiles_checked", 0L)
        set(v) = p.edit().putLong("route_tiles_checked", v).apply()

    /** Bajar teselas que no están guardadas (con datos móviles cuesta; en el monte no hay). */
    var online: Boolean
        get() = p.getBoolean("online", true)
        set(v) = p.edit().putBoolean("online", v).apply()

    /** La capa de Metro, Metro Ligero y Cercanías de Madrid en el mapa del móvil. */
    var transit: Boolean
        get() = p.getBoolean("transit", false)
        set(v) = p.edit().putBoolean("transit", v).apply()

    /** Los iconos del callejero y del híbrido que se ven (pestaña «Puntos»); sin tocar, los de serie. */
    var pois: Set<PoiCategory>
        get() = PoiCategory.parse(p.getString("pois", null))
        set(v) = p.edit().putString("pois", PoiCategory.format(v)).apply()

    /** Mantener la pantalla encendida mientras se ve el mapa. */
    var keepScreenOn: Boolean
        get() = p.getBoolean("keep_screen_on", false)
        set(v) = p.edit().putBoolean("keep_screen_on", v).apply()

    /** En el coche, el mapa con la dirección de la marcha hacia arriba (si no, el norte). */
    var carHeadingUp: Boolean
        get() = p.getBoolean("car_heading_up", true)
        set(v) = p.edit().putBoolean("car_heading_up", v).apply()

    /**
     * El mapa del coche: «vector» (el Mapa Base vectorial del IGN, de serie desde la 0.26.0) o la
     * clave de un `MapStyle` raster. Aparte del móvil: el coche quiere el callejero, el monte el topográfico.
     */
    var carStyle: String
        get() = p.getString("car_style", null) ?: "vector"
        set(v) = p.edit().putString("car_style", v).apply()

    /** El zoom del mapa del coche: el último que se dejó (Bruno: «selecciona por defecto el zoom que estás viendo»). */
    var carZoom: Double
        get() = p.getFloat("car_zoom", 14f).toDouble()
        set(v) = p.edit().putFloat("car_zoom", v.toFloat()).apply()

    /** Los últimos destinos elegidos al buscar desde el coche ([es.altamirano.gps.core.RecentPlaces]). */
    var recentPlaces: List<es.altamirano.gps.core.Place>
        get() = es.altamirano.gps.core.RecentPlaces.decode(p.getString("recent_places", null))
        set(v) = p.edit().putString("recent_places", es.altamirano.gps.core.RecentPlaces.encode(v)).apply()
}
