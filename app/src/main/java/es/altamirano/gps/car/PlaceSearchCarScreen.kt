package es.altamirano.gps.car

import android.text.SpannableString
import android.text.Spanned
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Distance
import androidx.car.app.model.DistanceSpan
import androidx.car.app.model.ItemList
import androidx.car.app.model.Row
import androidx.car.app.model.SearchTemplate
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.lifecycleScope
import es.altamirano.gps.R
import es.altamirano.gps.core.Geo
import es.altamirano.gps.core.Place
import es.altamirano.gps.core.RecentPlaces
import es.altamirano.gps.data.Gps
import es.altamirano.gps.data.Places
import es.altamirano.gps.data.Prefs
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Buscar un sitio desde el coche (nombre, dirección, pueblo, negocio) y hacerlo destino: tocar un
 * resultado calcula la ruta en coche, como un punto guardado. El teclado del coche sólo se puede
 * usar parado (lo bloquea Android Auto en marcha).
 */
class PlaceSearchCarScreen(car: CarContext, private val onPick: (Place) -> Unit) : Screen(car) {
    private var query = ""
    private var results: List<Place> = emptyList()
    private var loading = false
    private var message: String? = null
    private var job: Job? = null
    private val prefs = Prefs(car)
    /** Sin buscar todavía, los últimos destinos elegidos: un toque y a calcular la ruta. */
    private var recent = prefs.recentPlaces

    /**
     * Sólo al pulsar buscar (o al dictar). Antes buscaba sola a los 500 ms de dejar de escribir y rehacía la
     * plantilla (con «cargando» y luego los resultados con el teclado escondido): a las cuatro o cinco
     * letras se cerraba el teclado y no dejaba seguir escribiendo (Bruno, 3-dic-2026).
     */
    private fun search(text: String) {
        query = text
        job?.cancel()
        if (text.trim().length < 3) { results = emptyList(); loading = false; message = "Escribe al menos tres letras"; invalidate(); return }
        job = lifecycleScope.launch {
            loading = true; invalidate()
            when (val r = Places.search(carContext, text)) {
                is Places.Result.Ok -> { results = r.places; message = if (r.places.isEmpty()) "No se ha encontrado nada" else null }
                is Places.Result.Failed -> { results = emptyList(); message = r.message }
            }
            loading = false; invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val b = SearchTemplate.Builder(object : SearchTemplate.SearchCallback {
            // Mientras se escribe sólo se guarda lo escrito (sin rehacer la plantilla: el teclado sigue abierto),
            // para que al volver a tocar la caja siga ahí.
            override fun onSearchTextChanged(searchText: String) { query = searchText }
            override fun onSearchSubmitted(searchText: String) = search(searchText)
        }).setHeaderAction(Action.BACK).setSearchHint("Dirección, pueblo, sitio…").setInitialSearchText(query)
            // Con destinos recientes que enseñar, el teclado (que en el coche tapa todo) sólo al tocar la caja.
            .setShowKeyboardByDefault(results.isEmpty() && (recent.isEmpty() || message != null))
        if (loading) return b.setLoading(true).build()
        val limit = runCatching {
            carContext.getCarService(ConstraintManager::class.java).getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        }.getOrDefault(6)
        val loc = Gps.position.value?.takeIf { Gps.isFresh(it) }
        val list = ItemList.Builder()
        message?.let { list.setNoItemsMessage(it) }
        // Sin resultados (ni mensaje de una búsqueda), los recientes.
        val shown = results.ifEmpty { if (message == null) recent else emptyList() }
        for (p in shown.take(limit)) {
            val row = Row.Builder().setTitle(p.name)
                .setImage(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.car_place)).build())
                .setOnClickListener {
                    prefs.recentPlaces = RecentPlaces.add(prefs.recentPlaces, p)
                    screenManager.popToRoot(); onPick(p)
                }
            val km = loc?.let { Geo.distanceM(it.latitude, it.longitude, p.lat, p.lon) / 1000.0 }
            val text = SpannableString((if (km != null) "· " else "") + p.detail)
            if (km != null) {
                val d = if (km < 1) Distance.create(km * 1000, Distance.UNIT_METERS) else Distance.create(km, Distance.UNIT_KILOMETERS)
                text.setSpan(DistanceSpan.create(d), 0, 1, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
            }
            if (text.isNotBlank()) row.addText(text)
            if (results.isEmpty()) row.setImage(CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.car_history)).build())
            list.addItem(row.build())
        }
        return b.setItemList(list.build()).build()
    }
}
