package es.altamirano.gps.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import es.altamirano.gps.core.PoiCategory
import es.altamirano.gps.core.PoiGroup

/**
 * Ajustes → Puntos del mapa: qué iconos salen en el callejero y el híbrido (el estilo del CNIG trae
 * decenas: antenas, torres eléctricas, depuradoras…). Cada grupo va plegado con cuántos tiene puestos;
 * se guarda al tocar ([set]); el mapa lo aplica al volver a él y el coche, al cambiar de mapa o al
 * volver a abrirlo.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PoiSettings(on: Set<PoiCategory>, set: (Set<PoiCategory>) -> Unit) {
    var openGroup by rememberSaveable { mutableStateOf<String?>(null) }
    Text("Son los del Mapa Base del IGN, en el callejero y el híbrido (también en el coche). " +
        "Farmacias no hay: el IGN no las tiene. Los nombres de calles, pueblos y ríos salen siempre.",
        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { set(PoiCategory.DEFAULT) }) { Text("Los de serie") }
        OutlinedButton(onClick = { set(PoiCategory.entries.toSet()) }) { Text("Todos") }
        OutlinedButton(onClick = { set(emptySet()) }) { Text("Ninguno") }
    }
    Column {
        PoiGroup.entries.forEachIndexed { i, g ->
            val cats = PoiCategory.entries.filter { it.group == g }
            val count = cats.count { it in on }
            val open = openGroup == g.name
            val turn by animateFloatAsState(if (open) 180f else 0f, label = "flecha")
            if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth().clickable { openGroup = if (open) null else g.name }.padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(g.label, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Text(if (count == 0) "Ninguno" else if (count == cats.size) "Todos (${cats.size})" else "$count de ${cats.size}",
                        fontSize = 12.sp, color = if (count > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.Filled.ExpandMore, if (open) "Plegar" else "Desplegar", Modifier.rotate(turn), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            AnimatedVisibility(open) {
                Column(Modifier.padding(start = 8.dp, bottom = 8.dp)) {
                    val all = count == cats.size
                    Text(if (all) "Quitar todos" else "Poner todos", fontSize = 13.sp, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { set(if (all) on - cats.toSet() else on + cats) }.padding(vertical = 6.dp))
                    cats.forEach { c ->
                        Row(Modifier.fillMaxWidth().clickable { set(if (c in on) on - c else on + c) }.padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(c.label, Modifier.weight(1f), fontSize = 15.sp)
                            Switch(c in on, { v -> set(if (v) on + c else on - c) })
                        }
                    }
                }
            }
        }
    }
}
