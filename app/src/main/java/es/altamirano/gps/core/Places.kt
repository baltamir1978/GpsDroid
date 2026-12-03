package es.altamirano.gps.core

import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

/** Un sitio encontrado buscando por nombre o dirección: lo que se enseña y dónde está. */
data class Place(val name: String, val detail: String, val lat: Double, val lon: Double) {
    /** Como punto (sin guardar) para la ruta o la flecha. Id negativo: no choca con los guardados. */
    fun toWaypoint() = Waypoint(-1L - (name.hashCode().toLong() and 0xffffffL), name, lat, lon)
}

/**
 * Los últimos destinos elegidos al buscar (Bruno, 3-dic-2026: «guárdame las últimas dos o tres
 * búsquedas»): el más nuevo primero, sin repetir (el mismo sitio a menos de 50 m sube arriba), como
 * mucho [MAX]. Se guardan como texto, una línea por sitio con los campos separados por tabuladores.
 */
object RecentPlaces {
    const val MAX = 3

    fun add(list: List<Place>, p: Place): List<Place> =
        (listOf(p) + list.filterNot { Geo.distanceM(it.lat, it.lon, p.lat, p.lon) < 50 }).take(MAX)

    fun encode(list: List<Place>): String = list.joinToString("\n") { p ->
        listOf(p.name, p.detail).joinToString("\t") { it.replace('\t', ' ').replace('\n', ' ') } +
            "\t" + p.lat + "\t" + p.lon
    }

    fun decode(text: String?): List<Place> = text.orEmpty().lines().mapNotNull { line ->
        val f = line.split('\t')
        if (f.size != 4) return@mapNotNull null
        val lat = f[2].toDoubleOrNull() ?: return@mapNotNull null
        val lon = f[3].toDoubleOrNull() ?: return@mapNotNull null
        Place(f[0], f[1], lat, lon)
    }.take(MAX)
}

/**
 * Buscar sitios en **Photon** (photon.komoot.io): buscador libre sobre OpenStreetMap, sin clave y
 * pensado para buscar mientras se escribe. Encuentra direcciones, calles, pueblos, montes y
 * negocios. Se le pasa la posición para que lo cercano salga antes. Nada de Google.
 *
 * Con un número en lo buscado (una dirección), además **CartoCiudad** (IGN, sin clave): OpenStreetMap
 * no tiene los portales de muchas calles (de Alonso Cano, en Madrid, sólo la calle; Bruno buscó un
 * número y le salía la calle sin él), y CartoCiudad tiene los de toda España, sacados del Catastro y
 * de los ayuntamientos. No ordena por cercanía: se ordena aquí.
 */
object PlaceSearch {
    const val BASE = "https://photon.komoot.io/api/"
    const val LIMIT = 12

    fun url(query: String, lat: Double? = null, lon: Double? = null): String {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val near = if (lat != null && lon != null) "&lat=%.5f&lon=%.5f".format(Locale.ROOT, lat, lon) else ""
        return "$BASE?q=$q&limit=$LIMIT$near"
    }

    const val CARTOCIUDAD = "https://www.cartociudad.es/geocoder/api/geocoder/candidates"

    /** Si lo buscado lleva un número suelto («alonso cano 56», «mayor 3b»): es una dirección. */
    fun looksLikeAddress(query: String): Boolean = Regex("""(^|\s|,)\d+[a-zA-Z]?($|\s|,)""").containsMatchIn(query.trim())

    fun cartoCiudadUrl(query: String): String = "$CARTOCIUDAD?q=${URLEncoder.encode(query.trim(), "UTF-8")}&limit=20"

    /** El municipio de un punto (CartoCiudad, búsqueda inversa). */
    fun cartoCiudadReverseUrl(lat: Double, lon: Double): String =
        "https://www.cartociudad.es/geocoder/api/geocoder/reverseGeocode?lon=%.5f&lat=%.5f".format(Locale.ROOT, lon, lat)

    /** Lee el municipio («muni») de la respuesta de la búsqueda inversa; null si no viene. */
    fun parseReverseTown(json: String): String? = runCatching { JSONObject(json).optString("muni").trim() }.getOrNull()
        ?.takeIf { it.isNotEmpty() && it != "null" }

    /**
     * La vía de un punto en **Nominatim** (OpenStreetMap), búsqueda inversa a nivel de calle. Para el
     * nombre que va al head-up del coche: el punto sale de la ruta de BRouter, que va por las vías de
     * OpenStreetMap, así que cae encima de la que se toma y Nominatim devuelve ésa, también en autopistas
     * y rondas. CartoCiudad sólo sabe de portales: en la M-30 o la M-40 daba la calle de al lado (Bruno,
     * 1-dic-2026: «marca Monasterio de Silos hasta cuando está en la M-607… no marca la M-30 ni la M-40»).
     */
    fun nominatimReverseUrl(lat: Double, lon: Double): String =
        "https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=17&namedetails=1&addressdetails=0&accept-language=es" +
            "&lat=%.6f&lon=%.6f".format(Locale.ROOT, lat, lon)

    /**
     * El nombre para el coche de la respuesta de [nominatimReverseUrl]: en autopistas y autovías la
     * matrícula («M-40», no «Calle de Manuel Azaña», que es como se llama en OpenStreetMap); en lo
     * demás, el nombre (o la matrícula si no lo tiene). Una plaza sale como plaza. null si no es una
     * vía ni una plaza, no tiene nombre o queda a más de [maxM].
     */
    fun parseNominatimStreet(json: String, lat: Double, lon: Double, maxM: Double = 150.0): String? = runCatching {
        val o = JSONObject(json)
        val category = o.optString("category"); val type = o.optString("type")
        if (category != "highway" && !(category == "place" && type == "square")) return null
        val pLat = o.optString("lat").toDoubleOrNull(); val pLon = o.optString("lon").toDoubleOrNull()
        if (pLat == null || pLon == null || Geo.distanceM(lat, lon, pLat, pLon) > maxM) return null
        val names = o.optJSONObject("namedetails")
        fun field(k: String) = names?.optString(k)?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
        val name = field("name") ?: o.optString("name").trim().takeIf { it.isNotEmpty() && it != "null" }
        val ref = field("ref")?.substringBefore(';')?.trim()
        if (type in setOf("motorway", "trunk", "motorway_link", "trunk_link")) ref ?: name else name ?: ref
    }.getOrNull()

    /**
     * La calle de la búsqueda inversa («PLAZA» + «PUERTA DEL SOL» → «Plaza Puerta del Sol»), sólo si el
     * portal que da está a menos de [maxM] del punto: CartoCiudad devuelve el portal más cercano aunque
     * esté lejos (en una carretera, el de un pueblo al lado), y entonces mejor no decir nada.
     */
    fun parseReverseStreet(json: String, lat: Double, lon: Double, maxM: Double = 60.0): String? = runCatching {
        val o = JSONObject(json)
        val address = o.optString("address").trim().takeIf { it.isNotEmpty() && it != "null" } ?: return null
        val pLat = o.optDouble("lat"); val pLon = o.optDouble("lng")
        if (pLat.isNaN() || pLon.isNaN() || Geo.distanceM(lat, lon, pLat, pLon) > maxM) return null
        val via = o.optString("tip_via").trim().takeIf { it.isNotEmpty() && it != "null" }
        titleCase(listOfNotNull(via, address).joinToString(" "))
    }.getOrNull()

    /**
     * Lo buscado con el municipio donde se está («eduardo dato 11» → «eduardo dato 11, Madrid»), o null
     * si ya lo lleva. CartoCiudad sólo devuelve unos seis resultados y no por cercanía: «eduardo dato 11»
     * da seis pueblos con esa calle y el Paseo de Eduardo Dato de Madrid ni sale (lo vio Bruno: le salía
     * primero el de Campanario, Badajoz). Con el municipio, sale el primero.
     */
    fun withTown(query: String, town: String?): String? {
        if (town.isNullOrBlank()) return null
        val q = query.trim()
        return if (fold(q).contains(fold(town))) null else "$q, $town"
    }

    /** El número de portal escrito («alonso cano 56» → 56), o null. */
    fun portalNumber(query: String): Int? =
        Regex("""(?:^|\s|,)(\d+)[a-zA-Z]?(?:$|\s|,)""").find(query.trim())?.groupValues?.get(1)?.toIntOrNull()

    /** Sin tildes y en minúsculas, para comparar nombres. */
    private fun fold(s: String) = java.text.Normalizer.normalize(s.lowercase(Locale.ROOT), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}"), "")

    /**
     * Lee la respuesta de CartoCiudad (una lista JSON). Sólo los portales (`type` = «portal»): lo
     * demás (calles, municipios) ya lo da Photon. «CALLE ALONSO CANO 58, Madrid» pasa a «Calle Alonso
     * Cano 58» con «Madrid, 28003, Madrid» de detalle. Con posición, los más cerca primero.
     */
    fun parseCartoCiudad(json: String, lat: Double? = null, lon: Double? = null, number: Int? = null): List<Place> {
        val list = runCatching { org.json.JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Place>()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (o.optString("type") != "portal") continue
            // Con el municipio, CartoCiudad añade los portales de al lado (10, 12, 13…): sólo el pedido.
            if (number != null && o.optInt("portalNumber", -1) != number) continue
            val la = o.optDouble("lat", Double.NaN); val lo = o.optDouble("lng", Double.NaN)
            if (la.isNaN() || lo.isNaN()) continue
            fun s(k: String) = o.optString(k, "").trim().takeIf { it.isNotEmpty() && it != "null" }
            val town = s("poblacion") ?: s("muni")
            // «CALLE ALONSO CANO 58, Madrid»: fuera el pueblo del final (sólo el del final: Zaragoza da
            // «CALLE DATO, EDUARDO 11, Zaragoza», con una coma dentro del nombre).
            val address = o.optString("address").trim().substringBeforeLast(",").trim().takeIf { it.isNotEmpty() } ?: continue
            val detail = listOfNotNull(town, s("postalCode"), s("province")?.takeIf { it != town }).joinToString(", ")
            out += Place(titleCase(address), detail, la, lo)
        }
        return if (lat != null && lon != null) out.sortedBy { Geo.distanceM(lat, lon, it.lat, it.lon) } else out
    }

    /** Los portales de CartoCiudad primero (son lo que se buscaba), y de Photon lo que no repita uno de ellos. */
    fun merge(portals: List<Place>, photon: List<Place>): List<Place> =
        portals + photon.filter { p -> portals.none { Geo.distanceM(it.lat, it.lon, p.lat, p.lon) < 30 } }

    /**
     * Junta los portales de las dos búsquedas de CartoCiudad (con el municipio y sin él) sin repetir y,
     * con posición, los más cerca primero.
     */
    fun joinPortals(lists: List<List<Place>>, lat: Double?, lon: Double?): List<Place> {
        val all = lists.flatten().fold(ArrayList<Place>()) { acc, p ->
            if (acc.none { Geo.distanceM(it.lat, it.lon, p.lat, p.lon) < 5 }) acc += p
            acc
        }
        return if (lat != null && lon != null) all.sortedBy { Geo.distanceM(lat, lon, it.lat, it.lon) } else all
    }

    /** «CALLE DE LA ALONSO CANO» → «Calle de la Alonso Cano»: CartoCiudad lo da todo en mayúsculas. */
    internal fun titleCase(text: String): String {
        val small = setOf("de", "del", "la", "las", "los", "el", "y", "e", "a", "en")
        return text.lowercase(Locale.ROOT).split(' ').mapIndexed { i, w ->
            if (i > 0 && w in small) w else w.replaceFirstChar { it.titlecase(Locale.ROOT) }
        }.joinToString(" ")
    }

    /** Lee la respuesta (GeoJSON) de Photon. Lo que no trae nombre ni calle se queda fuera; sin repetidos. */
    fun parsePhoton(json: String): List<Place> {
        val features = JSONObject(json).optJSONArray("features") ?: return emptyList()
        val out = ArrayList<Place>()
        for (i in 0 until features.length()) {
            val f = features.optJSONObject(i) ?: continue
            val c = f.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
            if (c.length() < 2) continue
            val p = f.optJSONObject("properties") ?: JSONObject()
            fun s(k: String) = p.optString(k, "").trim().takeIf { it.isNotEmpty() }
            val street = listOfNotNull(s("street"), s("housenumber")).joinToString(" ").takeIf { it.isNotEmpty() }
            val town = s("city") ?: s("town") ?: s("village") ?: s("locality") ?: s("county")
            val name = s("name") ?: street ?: town ?: continue
            val detail = listOfNotNull(street?.takeIf { it != name }, town?.takeIf { it != name }, s("state")?.takeIf { it != town && it != name })
                .distinct().joinToString(", ")
            out += Place(name, detail, c.getDouble(1), c.getDouble(0))
        }
        // Photon da a veces el mismo sitio dos veces (un nodo y su edificio): mismo nombre a menos de 50 m.
        return out.fold(ArrayList()) { acc, p ->
            if (acc.none { it.name == p.name && Geo.distanceM(it.lat, it.lon, p.lat, p.lon) < 50 }) acc += p
            acc
        }
    }
}
