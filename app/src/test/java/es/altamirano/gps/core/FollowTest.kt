package es.altamirano.gps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos

/** Seguir un track: dónde caes, cuánto queda, salirse y volver, llegar. */
class FollowTest {
    private val lat0 = 40.8
    private val lon0 = -3.9
    private val mLat = 111_195.0
    private val mLon = 111_195.0 * cos(Math.toRadians(lat0))

    /** Un punto a [north] y [east] metros del origen. */
    private fun at(north: Double, east: Double = 0.0, ele: Double? = null) = TrackPoint(lat0 + north / mLat, lon0 + east / mLon, ele)

    /** 1 km hacia el norte, un punto cada 100 m, subiendo 10 m en cada uno. */
    private val straight = (0..10).map { at(it * 100.0, ele = 1000.0 + it * 10) }

    @Test fun dondeCaesYCuantoQueda() {
        val r = FollowRoute(straight)
        assertEquals(1000.0, r.totalM, 2.0)
        val m = r.locate(at(450.0, 20.0).lat, at(450.0, 20.0).lon)!!
        assertEquals(20.0, m.offM, 1.0)
        assertEquals(450.0, m.alongM, 2.0)
        assertEquals(4, m.segment)
        assertEquals(1045.0, r.elevationAt(450.0)!!, 0.5)

        val f = TrackFollower(r)
        f.update(at(0.0).lat, at(0.0).lon, 5.0, 0.0)
        assertEquals(FollowStatus.ON_TRACK, f.status)
        f.update(at(450.0).lat, at(450.0).lon, 5.0, 450.0)
        val fix = f.last!!
        assertEquals(550.0, fix.remainingM, 3.0)
        // Del punto siguiente (500 m) al final: 50 m de subida y nada de bajada.
        assertEquals(50.0, fix.remainingAscentM!!, 0.1)
        assertEquals(0.0, fix.remainingDescentM!!, 0.1)
        // A 1 m/s, lo que queda son ~550 s.
        assertEquals(550.0, fix.remainingS!!.toDouble(), 10.0)
    }

    @Test fun salirseYVolverAvisanUnaVez() {
        val f = TrackFollower(FollowRoute(straight))
        assertNull(f.update(at(100.0).lat, at(100.0).lon, 5.0, 0.0))
        // Un solo salto lejos (ruido del GPS) no avisa; el segundo sí.
        assertNull(f.update(at(200.0, 70.0).lat, at(200.0, 70.0).lon, 5.0, 10.0))
        assertEquals(FollowEvent.LEFT_TRACK, f.update(at(210.0, 75.0).lat, at(210.0, 75.0).lon, 5.0, 20.0))
        assertEquals(FollowStatus.OFF_TRACK, f.status)
        // Volver queda justo al oeste, a 75 m (no a un punto anterior del mismo tramo recto).
        assertEquals("O", Direction.cardinal(f.last!!.bearingToTrack))
        assertEquals(75.0, f.last!!.match.offM, 1.0)
        assertEquals(210.0, f.last!!.match.alongM, 1.0)
        assertNull(f.update(at(220.0, 60.0).lat, at(220.0, 60.0).lon, 5.0, 30.0))
        assertEquals(FollowEvent.BACK_ON_TRACK, f.update(at(230.0, 5.0).lat, at(230.0, 5.0).lon, 5.0, 40.0))
        assertEquals(FollowStatus.ON_TRACK, f.status)
    }

    @Test fun lejosAlEmpezarNoEsSalirse() {
        val f = TrackFollower(FollowRoute(straight))
        assertNull(f.update(at(-500.0).lat, at(-500.0).lon, 5.0, 0.0))
        assertNull(f.update(at(-490.0).lat, at(-490.0).lon, 5.0, 10.0))
        assertEquals(FollowStatus.APPROACHING, f.status)
        assertEquals("N", Direction.cardinal(f.last!!.bearingToTrack))
        assertEquals(490.0, f.last!!.match.offM, 3.0)
        // Las posiciones malas no cuentan.
        assertNull(f.update(at(0.0).lat, at(0.0).lon, 80.0, 20.0))
        assertEquals(FollowStatus.APPROACHING, f.status)
        f.update(at(0.0).lat, at(0.0).lon, 5.0, 30.0)
        assertEquals(FollowStatus.ON_TRACK, f.status)
    }

    @Test fun idaYVueltaNoSaltaAlOtroLado() {
        // 1 km al norte y vuelta por el mismo camino.
        val track = (0..10).map { at(it * 100.0) } + (9 downTo 0).map { at(it * 100.0) }
        val f = TrackFollower(FollowRoute(track))
        var t = 0.0
        // A la ida, a 300 m: llevas 300, no 1700.
        for (n in 0..6) { f.update(at(n * 50.0).lat, at(n * 50.0).lon, 5.0, t); t += 50 }
        assertEquals(300.0, f.last!!.match.alongM, 3.0)
        assertNull(f.last!!.remainingAscentM)
        // Un poco apartado del camino, se cae en el punto de enfrente, no en el de donde ibas.
        f.update(at(320.0, 30.0).lat, at(320.0, 30.0).lon, 5.0, t)
        assertEquals(320.0, f.last!!.match.alongM, 1.0)
        assertEquals(30.0, f.last!!.match.offM, 1.0)
        // Hasta la vuelta y de nuevo a 300 m: ahora llevas 1700.
        for (n in 7..20) { f.update(at(n * 50.0).lat, at(n * 50.0).lon, 5.0, t); t += 50 }
        for (n in 19 downTo 6) { f.update(at(n * 50.0).lat, at(n * 50.0).lon, 5.0, t); t += 50 }
        assertEquals(1700.0, f.last!!.match.alongM, 3.0)
        assertEquals(300.0, f.last!!.remainingM, 3.0)
    }

    @Test fun circularLlegaAlFinalNoAlEmpezar() {
        // Un cuadrado de 400 m de lado que empieza y acaba en el mismo sitio.
        val track = listOf(at(0.0), at(400.0), at(400.0, 400.0), at(0.0, 400.0), at(0.0))
        val f = TrackFollower(FollowRoute(track))
        assertNull(f.update(at(0.0).lat, at(0.0).lon, 5.0, 0.0))
        assertEquals(FollowStatus.ON_TRACK, f.status)
        assertEquals(0.0, f.last!!.match.alongM, 1.0)
        var t = 0.0
        val walk = (1..8).map { at(it * 50.0) } + (1..8).map { at(400.0, it * 50.0) } +
            (7 downTo 0).map { at(it * 50.0, 400.0) } + (7 downTo 1).map { at(0.0, it * 50.0) }
        var arrived: FollowEvent? = null
        for (p in walk) { t += 50; f.update(p.lat, p.lon, 5.0, t)?.let { arrived = it } }
        assertNull(arrived)
        assertEquals(FollowEvent.ARRIVED, f.update(at(0.0, 10.0).lat, at(0.0, 10.0).lon, 5.0, t + 50))
        assertEquals(FollowStatus.ARRIVED, f.status)
        assertEquals(0.0, f.last!!.remainingM, 0.01)
    }

    @Test fun pasilloDeTeselasDelCamino() {
        // 10 km hacia el norte, ±500 m: a z15 (teselas de ~920 m a esta latitud) son ~11 de alto y 2-3 de ancho.
        val route = (0..100).map { at(it * 100.0) }
        val t15 = RouteCorridor.tiles(route, 500.0, 15)
        assertTrue("${t15.size}", t15.size in 20..40)
        // Cada tesela del pasillo está a menos de 500 m (más media tesela) del camino.
        // A z17 las teselas son 4 veces más pequeñas por lado: de 6 a 16 veces más (26 → 288 en esta prueba).
        val t17 = RouteCorridor.tiles(route, 500.0, 17)
        assertTrue("${t17.size} / ${t15.size}", t17.size in 6 * t15.size..16 * t15.size)
        // Con un tope pequeño, se quitan los zooms de más detalle.
        val plan = RouteCorridor.plan(route, 500.0, 10, 17, listOf(MapLayer.TOPO), maxTiles = 200)
        assertTrue(plan.sumOf { it.second.size } <= 200)
        assertTrue(plan.maxOf { it.second.first().z } < 17)
    }

    @Test fun alRevesYAltitudRelativa() {
        val r = FollowRoute(straight).reversed()
        assertEquals(0.0, r.remainingAscentFrom(0), 0.1)
        assertEquals(100.0, r.remainingDescentFrom(0), 0.1)
        assertNotNull(r.locate(at(1000.0).lat, at(1000.0).lon))
        assertEquals(0.0, r.locate(at(1000.0).lat, at(1000.0).lon)!!.alongM, 1.0)

        assertEquals("230 m más arriba", Altitude.relative(1230.0, 1000.0))
        assertEquals("1.085 m más abajo", Altitude.relative(100.0, 1185.0))
        assertEquals("a tu altura", Altitude.relative(1004.0, 1000.0))
        assertNull(Altitude.relative(null, 1000.0))
        assertEquals("1.245 m", Altitude.format(1245.4))
        assertTrue(Altitude.relative(1000.0, null) == null)
    }

    /**
     * En coche, con los tiempos de BRouter: lo que queda sale de ellos desde el primer momento y luego
     * se corrige con el ritmo de los últimos minutos, no con el de la salida (Bruno, 1-dic-2026: al salir
     * de casa marcaba más de 40 min para un trayecto de unos 20).
     */
    @Test fun horaDeLlegadaEnCocheConLosTiemposDeBRouter() {
        // 10 km hacia el norte, un punto cada 100 m, previstos a 10 m/s (1000 s en total).
        val pts = (0..100).map { at(it * 100.0) }
        val r = FollowRoute(pts, times = (0..100).map { it * 10.0 })
        assertEquals(450.0, r.timeAt(4500.0)!!, 0.5)
        val f = TrackFollower(r)
        f.update(at(0.0).lat, at(0.0).lon, 5.0, 0.0)
        assertEquals(1000.0, f.last!!.remainingS!!.toDouble(), 2.0)
        // Los primeros 500 m, muy despacio (el garaje, las primeras calles): 150 s en vez de 50.
        var t = 0.0
        for (n in 1..5) { t += 30.0; f.update(at(n * 100.0).lat, at(n * 100.0).lon, 5.0, t) }
        // Lo que queda (950 s previstos) sube, pero poco: lo reciente pesa según lo que lleva mirado.
        val slow = f.last!!.remainingS!!.toDouble()
        assertTrue("$slow", slow in 950.0..1300.0)
        // Luego, siete minutos al ritmo previsto: la salida ya no cuenta.
        for (n in 6..47) { t += 10.0; f.update(at(n * 100.0).lat, at(n * 100.0).lon, 5.0, t) }
        assertEquals(530.0, f.last!!.remainingS!!.toDouble(), 10.0)
        // Y en autopista, más rápido de lo previsto (el doble): baja, hasta ×0,6 como mucho.
        for (n in 48..90) { t += 5.0; f.update(at(n * 100.0).lat, at(n * 100.0).lon, 5.0, t) }
        // (Con margen: la llegada que se enseña se suaviza y va unos segundos por detrás.)
        assertEquals(100.0 * 0.6, f.last!!.remainingS!!.toDouble(), 20.0)
    }

    /** La hora de llegada no salta: ni con un semáforo en rojo ni al recalcular (Bruno, 3-dic-2026: «da saltos»). */
    @Test fun laHoraDeLlegadaNoDaSaltos() {
        val pts = (0..100).map { at(it * 100.0) }
        val r = FollowRoute(pts, times = (0..100).map { it * 10.0 })
        val f = TrackFollower(r)
        var t = 0.0
        // Cinco minutos al ritmo previsto: llegada a los 1000 s.
        for (n in 0..30) { f.update(at(n * 100.0).lat, at(n * 100.0).lon, 5.0, t); t += 10.0 }
        t -= 10.0
        val before = t + f.last!!.remainingS!!
        assertEquals(1000.0, before, 15.0)
        // Un semáforo en rojo de 60 s (posición quieta, una por segundo): la llegada se retrasa poco a poco,
        // sin saltar de una posición a otra.
        var prev = before
        for (k in 1..60) {
            t += 1.0; f.update(at(3000.0).lat, at(3000.0).lon, 5.0, t)
            val now = t + f.last!!.remainingS!!
            assertTrue("salto de ${now - prev} s", kotlin.math.abs(now - prev) <= 5.0)
            prev = now
        }
        // (Algo más que lo parado: lo reciente dice que vas más lento y eso cuenta para lo que queda.)
        assertTrue("$prev", prev - before in 0.0..120.0)
        // Al recalcular con la misma corrección, la llegada no vuelve de golpe a la de BRouter.
        val slow = TrackFollower(r, startFactor = 1.4)
        slow.update(at(0.0).lat, at(0.0).lon, 5.0, 0.0)
        assertEquals(1400.0, slow.last!!.remainingS!!.toDouble(), 2.0)
        assertEquals(1.4, slow.factor, 1e-9)
    }

    /** En un túnel la flecha se pinta en el punto estimado de la ruta, mirando hacia donde va el tramo. */
    @Test fun puntoDeLaRutaAUnaDistancia() {
        val r = FollowRoute((0..10).map { at(it * 100.0) })   // 1 km hacia el norte
        val (lat, lon, bearing) = r.positionAt(450.0)
        assertEquals(at(450.0).lat, lat, 1e-6)
        assertEquals(at(450.0).lon, lon, 1e-6)
        assertEquals(0.0, bearing, 0.5)
        assertEquals(at(1000.0).lat, r.positionAt(5000.0).first, 1e-6)   // más allá del final, el final
    }
}
