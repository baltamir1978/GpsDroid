package es.altamirano.gps.ui

import android.content.Context
import android.location.Location
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DirectionsBike
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.DirectionsWalk
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.ForkLeft
import androidx.compose.material.icons.filled.ForkRight
import androidx.compose.material.icons.filled.RoundaboutLeft
import androidx.compose.material.icons.filled.RoundaboutRight
import androidx.compose.material.icons.filled.Straight
import androidx.compose.material.icons.filled.TurnLeft
import androidx.compose.material.icons.filled.TurnRight
import androidx.compose.material.icons.filled.TurnSharpLeft
import androidx.compose.material.icons.filled.TurnSharpRight
import androidx.compose.material.icons.filled.TurnSlightLeft
import androidx.compose.material.icons.filled.TurnSlightRight
import androidx.compose.material.icons.filled.UTurnLeft
import androidx.compose.material.icons.filled.UTurnRight
import androidx.compose.material.icons.filled.Directions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import es.altamirano.gps.core.Maneuver
import es.altamirano.gps.core.Maneuver.Kind
import es.altamirano.gps.core.TravelMode
import es.altamirano.gps.core.Waypoint
import es.altamirano.gps.data.Gps
import es.altamirano.gps.data.Routing
import es.altamirano.gps.data.RoutePreview
import es.altamirano.gps.data.RoutePreviewState
import es.altamirano.gps.core.Geo
import es.altamirano.common.ui.glass
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ButtonDefaults
import androidx.compose.ui.graphics.Color
import androidx.compose.material.icons.filled.AltRoute
import androidx.compose.material.icons.filled.Navigation
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import es.altamirano.gps.core.OfflineZone
import androidx.compose.material3.LinearWavyProgressIndicator
import kotlinx.coroutines.launch

/** Más que esto entre el final de la ruta y el destino se avisa (y al llegar se guía en línea recta). */
const val END_GAP_M = 50.0

/** El dibujo de cada maniobra (los de Material, los mismos que usan los navegadores de Android). */
fun maneuverIcon(m: Maneuver): ImageVector = when (m.kind) {
    Kind.LEFT -> Icons.Filled.TurnLeft
    Kind.RIGHT -> Icons.Filled.TurnRight
    Kind.SLIGHT_LEFT -> Icons.Filled.TurnSlightLeft
    Kind.SLIGHT_RIGHT -> Icons.Filled.TurnSlightRight
    Kind.SHARP_LEFT -> Icons.Filled.TurnSharpLeft
    Kind.SHARP_RIGHT -> Icons.Filled.TurnSharpRight
    Kind.KEEP_LEFT, Kind.EXIT_LEFT -> Icons.Filled.ForkLeft
    Kind.KEEP_RIGHT, Kind.EXIT_RIGHT -> Icons.Filled.ForkRight
    Kind.UTURN_LEFT, Kind.UTURN -> Icons.Filled.UTurnLeft
    Kind.UTURN_RIGHT -> Icons.Filled.UTurnRight
    Kind.ROUNDABOUT -> Icons.Filled.RoundaboutRight
    Kind.ROUNDABOUT_LEFT -> Icons.Filled.RoundaboutLeft
    Kind.END -> Icons.Filled.Flag
    else -> Icons.Filled.Straight
}

private fun modeIcon(m: TravelMode) = when (m) {
    TravelMode.FOOT -> Icons.Filled.DirectionsWalk
    TravelMode.BIKE -> Icons.Filled.DirectionsBike
    TravelMode.CAR -> Icons.Filled.DirectionsCar
}

private fun lastMode(context: Context) =
    TravelMode.fromKey(context.getSharedPreferences("gps", Context.MODE_PRIVATE).getString("travel_mode", null))

/**
 * «Ruta hasta aquí»: elegir cómo (a pie, en bici, en coche), calcular la ruta desde donde estás con
 * el motor de BRouter que lleva la app y empezar a ir por ella. Si faltan los datos de rutas de la
 * zona, ofrece bajarlos (una vez; luego van sin conexión). [onStarted]: cerrar la ficha.
 */
@Composable
fun RouteToButton(w: Waypoint, loc: Location?, onStarted: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var askMode by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    // Faltan cuadros: cuáles, lo que pesan (null mientras se pregunta) y con qué modo se iba a calcular.
    var missing by remember { mutableStateOf<Triple<List<String>, Long?, TravelMode>?>(null) }
    // Bajando: cuadro, bytes y total.
    var downloading by remember { mutableStateOf<Triple<String, Long, Long>?>(null) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }

    lateinit var calculate: (TravelMode) -> Unit
    calculate = calc@{ mode ->
        context.getSharedPreferences("gps", Context.MODE_PRIVATE).edit { putString("travel_mode", mode.name) }
        // La de ahora, no la de cuando se abrió la ficha: tras bajar un cuadro pueden haber pasado minutos.
        // Sin señal, desde la última posición conocida (la bola gris del mapa).
        val here = (Gps.position.value ?: loc)?.takeIf { Gps.isFresh(it) } ?: Gps.routeStart(context)
        if (here == null) { error = "Todavía no hay posición del GPS: la ruta sale desde donde estás."; return@calc }
        val heading = if (Gps.isFresh(here)) here.travelHeading(1f) else null
        working = scope.launch {
            val r = Routing.route(context, here.latitude to here.longitude, w.lat to w.lon, mode, heading)
            working = null
            when (r) {
                is Routing.Result.Failed -> error = r.message
                is Routing.Result.MissingTiles -> {
                    missing = Triple(r.tiles, null, mode)
                    // Lo que pesan, para decirlo antes de bajar nada.
                    val sizes = withContext(Dispatchers.IO) { r.tiles.map { Routing.remoteSize(it) } }
                    if (missing?.first == r.tiles) missing = Triple(r.tiles, sizes.filterNotNull().sum().takeIf { sizes.all { it != null } }, mode)
                }
                is Routing.Result.Ok -> {
                    // Primero se ve en el mapa, con sus datos y las alternativas; desde ahí se empieza.
                    RoutePreview.show(context, r.route, w.name, w.lat, w.lon, mode, here.latitude to here.longitude, heading)
                    onStarted()
                }
            }
        }
    }
    val downloadThenRoute: (List<String>, TravelMode) -> Unit = { tiles, mode ->
        downloadJob = scope.launch {
            for (name in tiles) {
                downloading = Triple(name, 0L, 0L)
                val err = Routing.download(context, name) { got, total -> downloading = Triple(name, got, total) }
                if (err != null) { downloading = null; error = err; return@launch }
            }
            downloading = null
            calculate(mode)
        }
    }

    OutlinedButton(onClick = { askMode = true }) {
        Icon(Icons.Filled.Directions, null); Text("  Ruta hasta aquí")
    }

    if (askMode) AlertDialog(onDismissRequest = { askMode = false },
        title = { Text("Ruta hasta «${w.name}»") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Por caminos y carreteras, sin conexión (datos de OpenStreetMap). ¿Cómo vas?", fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                val last = lastMode(context)
                // Botones grandes, uno por modo; el último que se usó, relleno (lo normal es repetirlo).
                TravelMode.entries.forEach { m ->
                    val onClick = { askMode = false; calculate(m) }
                    val content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {
                        Icon(modeIcon(m), null, Modifier.size(24.dp))
                        Text("   ${m.label}", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    }
                    val mod = Modifier.fillMaxWidth().height(56.dp)
                    if (m == last) Button(onClick = onClick, mod, colors = ButtonDefaults.buttonColors(containerColor = MapColors.follow, contentColor = Color.White), content = content)
                    else FilledTonalButton(onClick = onClick, mod, content = content)
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { askMode = false }) { Text("Cancelar") } })

    working?.let { job ->
        // Atrás también cancela (antes no hacía nada).
        AlertDialog(onDismissRequest = { job.cancel(); working = null },
            title = { Text("Calculando la ruta…") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LoadingIndicator(Modifier.size(40.dp))
                    Text("  Puede tardar unos segundos si el destino está lejos.", fontSize = 14.sp)
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { job.cancel(); working = null }) { Text("Cancelar") } })
    }

    missing?.let { (tiles, bytes, mode) ->
        AlertDialog(onDismissRequest = { missing = null },
            title = { Text("Faltan los datos de rutas") },
            text = {
                Text("Para calcular rutas en esta zona hace falta bajar ${if (tiles.size == 1) "su cuadro de datos" else "${tiles.size} cuadros de datos"} " +
                    "(${tiles.joinToString()}${bytes?.let { ", " + OfflineZone.formatBytes(it) } ?: ""}). Se baja una vez: luego las rutas " +
                    "funcionan sin conexión. Mejor con wifi.")
            },
            confirmButton = { TextButton(onClick = { missing = null; downloadThenRoute(tiles, mode) }) { Text("Bajar") } },
            dismissButton = { TextButton(onClick = { missing = null }) { Text("Ahora no") } })
    }

    downloading?.let { (name, got, total) ->
        AlertDialog(onDismissRequest = {},
            title = { Text("Bajando datos de rutas") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Cuadro $name: ${OfflineZone.formatBytes(got)}${if (total > 0) " de " + OfflineZone.formatBytes(total) else ""}", fontSize = 14.sp)
                    if (total > 0) LinearWavyProgressIndicator(progress = { (got.toFloat() / total).coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
                    else LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                    Text("Si lo cancelas, la próxima vez sigue donde se quedó.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { downloadJob?.cancel(); downloading = null }) { Text("Cancelar") } })
    }

    error?.let { e ->
        AlertDialog(onDismissRequest = { error = null },
            title = { Text("No hay ruta") },
            text = { Text(e) },
            confirmButton = { TextButton(onClick = { error = null }) { Text("Vale") } })
    }
}

/**
 * Abajo en el mapa, con una ruta en vista previa: hasta dónde, un botón por cada ruta posible (con
 * su tiempo y su distancia; se calculan todas a la vez y se dibujan todas en el mapa) y, de la
 * elegida, el desnivel. «Empezar» va por la elegida.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun RoutePreviewCard(p: RoutePreviewState, modifier: Modifier, onSelect: (Int) -> Unit, onCancel: () -> Unit, onStart: () -> Unit) {
    val o = p.current
    Column(modifier.glass(RoundedCornerShape(28.dp)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(modeIcon(p.mode), null, tint = MapColors.follow)
            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                Text("Hasta «${p.destName}»", fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1)
                Text(if (p.loading) "Buscando otras rutas…" else if (p.options.size > 1) "${p.options.size} rutas: toca una (aquí o en el mapa)" else p.mode.label,
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (p.loading) LoadingIndicator(Modifier.size(28.dp))
        }
        // Un botón por ruta, como Waze: el tiempo grande y la distancia debajo.
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            p.options.forEachIndexed { i, opt ->
                FilterChip(selected = i == p.selected, onClick = { onSelect(i) },
                    leadingIcon = if (i == p.selected) ({ Icon(Icons.Filled.AltRoute, null, Modifier.size(18.dp)) }) else null,
                    label = {
                        Column(Modifier.padding(vertical = 4.dp)) {
                            Text(opt.route.totalS?.let { duration(it) } ?: "Ruta ${i + 1}", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                            Text(Geo.formatDistance(opt.lengthM), fontSize = 12.sp)
                        }
                    })
            }
        }
        if (o.ascentM != null && o.descentM != null)
            Text("↑ ${es.altamirano.gps.core.Altitude.format(o.ascentM)} ↓ ${es.altamirano.gps.core.Altitude.format(o.descentM)}", fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        // Lo que la ruta no cubre: hasta el punto no hay camino conocido (falta en OpenStreetMap o es privado).
        val gap = o.route.gapToM(p.destLat, p.destLon)
        if (gap > END_GAP_M) Text("La ruta acaba a ${Geo.formatDistance(gap)} del punto: no hay camino conocido hasta él. " +
            "Al final te guío en línea recta.", fontSize = 13.sp, color = MapColors.target, fontWeight = FontWeight.SemiBold)
        if (o.route.offroad) Text("Incluye pistas de tierra (la ruta por carretera se quedaba lejos).", fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        p.message?.let { Text(it, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onCancel) { Text("Cancelar") }
            Button(onClick = onStart, colors = ButtonDefaults.buttonColors(containerColor = MapColors.follow, contentColor = Color.White)) {
                Icon(Icons.Filled.Navigation, null); Text("  Empezar", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

/** «15 min», «1 h 20 min». */
fun duration(s: Long): String = if (s >= 3600) "${s / 3600} h ${(s % 3600) / 60} min" else "${(s / 60).coerceAtLeast(1)} min"
