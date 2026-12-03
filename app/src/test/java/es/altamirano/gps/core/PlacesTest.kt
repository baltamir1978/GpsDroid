package es.altamirano.gps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class PlacesTest {
    private fun resource(name: String) = javaClass.classLoader!!.getResource(name)!!.readText()

    @Test fun direccionesConNumero() {
        assertTrue(PlaceSearch.looksLikeAddress("alonso cano 56"))
        assertTrue(PlaceSearch.looksLikeAddress("calle mayor 3b, madrid"))
        assertTrue(PlaceSearch.looksLikeAddress("12 de octubre 4"))
        assertFalse(PlaceSearch.looksLikeAddress("mercadona segovia"))
        assertFalse(PlaceSearch.looksLikeAddress("m30"))           // una carretera, no un portal
        assertFalse(PlaceSearch.looksLikeAddress("a-6"))
    }

    @Test fun leeLosPortalesDeCartoCiudad() {
        // Respuesta real de CartoCiudad a «alonso cano 58» (27-nov-2026): cuatro portales en España.
        val sol = 40.4168 to -3.7038
        val list = PlaceSearch.parseCartoCiudad(resource("cartociudad-muestra.json"), sol.first, sol.second)
        assertEquals(4, list.size)
        // Desde Madrid, el de Madrid primero.
        assertEquals("Calle Alonso Cano 58", list[0].name)
        assertEquals("Madrid, 28003", list[0].detail)
        assertEquals(40.44262, list[0].lat, 1e-4)
        assertEquals("Plaza Alonso Cano 58", PlaceSearch.parseCartoCiudad(resource("cartociudad-muestra.json"))[0].name)
        assertTrue(PlaceSearch.parseCartoCiudad("no es json").isEmpty())
        assertEquals("Calle de la Reina 3", PlaceSearch.titleCase("CALLE DE LA REINA 3"))
        // Lo de Photon que cae encima de un portal no se repite; lo demás va detrás.
        val calle = Place("Calle de Alonso Cano", "Madrid", 40.4429, -3.6974)
        val portal = list[0]
        val encima = Place("Alonso Cano 58", "", portal.lat + 0.0001, portal.lon)
        assertEquals(listOf(portal, calle), PlaceSearch.merge(listOf(portal), listOf(encima, calle)))
    }

    @Test fun buscaTambienEnElMunicipio() {
        assertEquals("eduardo dato 11, Madrid", PlaceSearch.withTown("eduardo dato 11", "Madrid"))
        assertNull(PlaceSearch.withTown("alonso cano 56 madrid", "Madrid"))         // ya lo lleva
        assertNull(PlaceSearch.withTown("mayor 3, Cáceres", "Caceres"))             // sin mirar tildes
        assertNull(PlaceSearch.withTown("mayor 3", null))
        assertEquals(56, PlaceSearch.portalNumber("alonso cano 56"))
        assertEquals(3, PlaceSearch.portalNumber("calle mayor 3b, madrid"))
        assertNull(PlaceSearch.portalNumber("mercadona segovia"))
        // Respuesta real de la búsqueda inversa en Sol (recortada).
        assertEquals("Madrid", PlaceSearch.parseReverseTown("""{"province":"Madrid","muni":"Madrid","type":"portal","address":"PUERTA DEL SOL"}"""))
        assertNull(PlaceSearch.parseReverseTown("no es json"))
        // La calle de un punto: con su tipo de vía, y nada si el portal más cercano queda lejos.
        val sol = """{"type":"portal","address":"PUERTA DEL SOL","tip_via":"PLAZA","lat":40.41652,"lng":-3.70378}"""
        assertEquals("Plaza Puerta del Sol", PlaceSearch.parseReverseStreet(sol, 40.4168, -3.7038))
        assertNull(PlaceSearch.parseReverseStreet(sol, 40.4200, -3.7038))
        assertEquals("A-6", PlaceSearch.parseReverseStreet("""{"address":"A-6","tip_via":null,"lat":40.5,"lng":-3.9}""", 40.5, -3.9)?.uppercase())
        assertNull(PlaceSearch.parseReverseStreet("no es json", 40.0, -3.0))
        // Nominatim: en autopistas la matrícula, en lo demás el nombre; una plaza vale; otra cosa, no.
        val m40 = """{"category":"highway","type":"motorway","name":"Calle de Manuel Azaña","namedetails":{"ref":"M-40","name":"Calle de Manuel Azaña","int_ref":"E 05"},"lat":"40.4524598","lon":"-3.6049252"}"""
        assertEquals("M-40", PlaceSearch.parseNominatimStreet(m40, 40.45246, -3.604925))
        assertNull(PlaceSearch.parseNominatimStreet(m40, 40.46, -3.604925))
        val m12 = """{"category":"highway","type":"motorway","name":"M-12","namedetails":{"ref":"M-12"},"lat":"40.47464","lon":"-3.6013458"}"""
        assertEquals("M-12", PlaceSearch.parseNominatimStreet(m12, 40.47464, -3.601346))
        val alcala = """{"category":"highway","type":"secondary","name":"Calle de Alcalá","namedetails":{"name":"Calle de Alcalá","ref":"M-100"},"lat":"40.42","lon":"-3.686"}"""
        assertEquals("Calle de Alcalá", PlaceSearch.parseNominatimStreet(alcala, 40.42, -3.686))
        val plaza = """{"category":"place","type":"square","name":"Plaza de Castilla","namedetails":{"name":"Plaza de Castilla"},"lat":"40.4660366","lon":"-3.6893822"}"""
        assertEquals("Plaza de Castilla", PlaceSearch.parseNominatimStreet(plaza, 40.4655, -3.6895))
        val ramal = """{"category":"highway","type":"motorway_link","name":"","namedetails":{},"lat":"40.5","lon":"-3.7"}"""
        assertNull(PlaceSearch.parseNominatimStreet(ramal, 40.5, -3.7))
        assertNull(PlaceSearch.parseNominatimStreet("""{"category":"building","type":"yes","name":"Torre","lat":"40.5","lon":"-3.7"}""", 40.5, -3.7))
        assertNull(PlaceSearch.parseNominatimStreet("""{"error":"Unable to geocode"}""", 40.5, -3.7))
        // Con el municipio CartoCiudad añade los portales de al lado: sólo el pedido.
        val madrid = """[{"type":"portal","address":"PASEO EDUARDO DATO 11, Madrid","poblacion":"Madrid","province":"Madrid","postalCode":"28010","lat":40.4319,"lng":-3.6925,"portalNumber":11},
            {"type":"portal","address":"PASEO EDUARDO DATO 10, Madrid","poblacion":"Madrid","province":"Madrid","postalCode":"28010","lat":40.4322,"lng":-3.6930,"portalNumber":10}]"""
        val cerca = PlaceSearch.parseCartoCiudad(madrid, number = 11)
        assertEquals("Calle Dato, Eduardo 11", PlaceSearch.parseCartoCiudad(
            """[{"type":"portal","address":"CALLE DATO, EDUARDO 11, Zaragoza","poblacion":"Zaragoza","lat":41.6,"lng":-0.9,"portalNumber":11}]""")[0].name)
        assertEquals(listOf("Paseo Eduardo Dato 11"), cerca.map { it.name })
        // Las dos búsquedas juntas: sin repetir y, desde Sol, Madrid antes que Campanario.
        val campanario = Place("Calle Eduardo Dato 11", "Campanario, 06460, Badajoz", 38.864, -5.617)
        val juntos = PlaceSearch.joinPortals(listOf(cerca, listOf(campanario, cerca[0])), 40.4168, -3.7038)
        assertEquals(listOf("Paseo Eduardo Dato 11", "Calle Eduardo Dato 11"), juntos.map { it.name })
    }

    @Test fun leeLaRespuestaDePhoton() {
        // Respuesta real de Photon a «mercadona segovia» (27-nov-2026).
        val list = PlaceSearch.parsePhoton(resource("photon-muestra.json"))
        assertTrue(list.isNotEmpty())
        val first = list.first()
        assertEquals("Mercadona", first.name)
        assertTrue(first.detail, first.detail.contains("Segovia"))
        assertEquals(40.93, first.lat, 0.05)
        assertEquals(-4.10, first.lon, 0.05)
    }

    @Test fun sinNombreUsaLaCalleYQuitaRepetidos() {
        val json = """{"features":[
            {"geometry":{"coordinates":[-4.0045,40.8990]},"properties":{"street":"Calle de la Botica","housenumber":"7","city":"Real Sitio de San Ildefonso"}},
            {"geometry":{"coordinates":[-4.0046,40.8991]},"properties":{"street":"Calle de la Botica","housenumber":"7","city":"Real Sitio de San Ildefonso"}},
            {"geometry":{"coordinates":[-3.7,40.4]},"properties":{}},
            {"properties":{"name":"Sin sitio"}}
        ]}"""
        val list = PlaceSearch.parsePhoton(json)
        assertEquals(1, list.size)
        assertEquals("Calle de la Botica 7", list[0].name)
        assertEquals("Real Sitio de San Ildefonso", list[0].detail)
        assertTrue(list[0].toWaypoint().id < 0)
    }

    @Test fun urlConPosicion() {
        val u = PlaceSearch.url(" botica 7 ", 40.9, -4.0)
        assertEquals("https://photon.komoot.io/api/?q=botica+7&limit=12&lat=40.90000&lon=-4.00000", u)
    }

    @Test fun ultimosDestinosBuscados() {
        val sol = Place("Puerta del Sol", "Madrid", 40.4169, -3.7035)
        val t4 = Place("Terminal 4", "Barajas, Madrid", 40.4919, -3.5936)
        val granja = Place("La Granja", "Segovia", 40.8986, -4.0036)
        val alcala = Place("Calle de Alcalá 1", "Madrid", 40.4180, -3.7010)
        var l = RecentPlaces.add(emptyList(), sol)
        l = RecentPlaces.add(l, t4)
        l = RecentPlaces.add(l, granja)
        assertEquals(listOf(granja, t4, sol), l)
        // El mismo sitio otra vez sube arriba, sin repetirse.
        l = RecentPlaces.add(l, sol.copy(name = "Sol"))
        assertEquals(listOf("Sol", "La Granja", "Terminal 4"), l.map { it.name })
        // Como mucho tres: el más viejo se va.
        l = RecentPlaces.add(l, alcala)
        assertEquals(listOf("Calle de Alcalá 1", "Sol", "La Granja"), l.map { it.name })
        // Ida y vuelta por texto, también con tabuladores en el nombre.
        val raro = listOf(Place("Bar\tEl Sitio", "", 40.0, -3.0))
        assertEquals(l, RecentPlaces.decode(RecentPlaces.encode(l)))
        assertEquals("Bar El Sitio", RecentPlaces.decode(RecentPlaces.encode(raro)).single().name)
        assertEquals(emptyList<Place>(), RecentPlaces.decode(null))
        assertEquals(emptyList<Place>(), RecentPlaces.decode("basura"))
    }
}
