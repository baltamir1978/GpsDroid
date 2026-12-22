<p align="center"><img src="docs/icono.png" width="96" alt="Icono de IGN GPS"></p>

<h1 align="center">IGN GPS</h1>

<p align="center"><b>GPS de montaña con los mapas del Instituto Geográfico Nacional, rutas sin conexión y Android Auto</b></p>

<p align="center"><img alt="versión: 0.35.1" src="https://img.shields.io/badge/versi%C3%B3n-0.35.1-2E7D32"> <img alt="Android: 12+" src="https://img.shields.io/badge/Android-12%2B-3DDC84?logo=android&logoColor=white"> <img alt="GrapheneOS: sin Google" src="https://img.shields.io/badge/GrapheneOS-sin%20Google-1A73E8"> <img alt="Kotlin: Compose" src="https://img.shields.io/badge/Kotlin-Compose-7F52FF?logo=kotlin&logoColor=white"></p>

<p align="center">
  <img src="docs/capturas/gps-topografico.webp" width="160" alt="Mapa topográfico del IGN en el puerto de Navacerrada">
  <img src="docs/capturas/gps-ruta.webp" width="160" alt="Cuatro rutas a pie hasta Siete Picos para elegir">
  <img src="docs/capturas/gps-metro.webp" width="160" alt="Callejero vectorial con el metro de Madrid">
  <img src="docs/capturas/gps-buscar.webp" width="160" alt="Buscar un sitio">
  <img src="docs/capturas/gps-ajustes.webp" width="160" alt="Ajustes">
</p>

Es la versión para el móvil de [ZeroGPS](https://github.com/baltamir1978/ZeroGPS), la app del Cardputer Zero.

- 🗺️ **Mapas del IGN**: topográfico 1:25.000, ortofoto, híbrido y callejero vectorial, también sin cobertura.
- 🥾 **Rutas a pie, en bici y en coche** calculadas en el móvil con [BRouter](https://github.com/abrensch/brouter), sin conexión.
- 📍 **Tracks GPX**: grabar, importar y seguirlos, con perfil de altitud y avisos si te sales.
- 🚗 **Android Auto**, con radares y cámaras de semáforo.
- 🔒 **Sin servicios de Google**: hecha para GrapheneOS, sin cuentas ni analítica.

Se reparte por Google Play (prueba interna) y como APK firmado.

## Descargar

El APK firmado de la última versión está en **[Releases](../../releases/latest)**: se descarga y se abre en el móvil. Para Android Auto hay que instalarla desde Google Play (ver más abajo).

## Qué hace

- **Mapa** a pantalla completa con cuatro estilos:
  - **Topográfico**: el MTN 1:25.000 (hasta z17).
  - **Satélite**: la ortofoto PNOA (hasta z19).
  - **Híbrido**: la ortofoto con los nombres, calles y carreteras del Mapa Base vectorial encima.
  - **Callejero**: el Mapa Base vectorial del IGN, dibujado en el móvil (nítido a cualquier zoom; en
    el coche los nombres siguen derechos al girar).

  Todo con MapLibre (desde la 0.27.0; antes osmdroid).

  Tu posición con su precisión y, si te mueves, hacia dónde vas (sin señal del GPS, una aproximada
  por wifi y antenas si el sistema tiene encendida la ubicación por red, sin Google; con 50 m o menos de
  error vale también para rutas, guiar y puntos; los tracks se graban sólo con el GPS); seguir la posición, el nivel de
  zoom, la escala, y un botón para no usar la red (sólo lo guardado, sin gastar datos). El mapa se gira con dos dedos;
  girado, una brújula lo devuelve al norte. En modo escritorio, la
  rueda del ratón acerca y aleja por donde está el cursor.
- **Puntos del mapa** (en Ajustes): qué iconos del Mapa Base salen en el callejero y el híbrido (también en el
  coche), por categorías: hospitales, iglesias, policía, estaciones, carreteras… y, apagados de serie,
  antenas, torres eléctricas, depuradoras, polígonos y demás. Farmacias no hay: el IGN no las tiene.
- **Metro, Metro Ligero y Cercanías de Madrid** (botón del tren en la barra del mapa, sólo en el
  móvil): las líneas semitransparentes con su color encima de cualquier mapa, las estaciones y, al
  acercarse, su nombre con las líneas que paran. Va dentro de la app: funciona sin red.
- **Satélites**: el cielo con los satélites a la vista y los que se usan, por constelación, y el
  fix (coordenadas, altitud, precisión). Las altitudes son **sobre el nivel del mar**, como en
  los mapas (el GPS da la altura sobre el elipsoide, unos 50 m más en España; desde Android 14 se
  convierte). Los puntos guardados en el mapa toman la altitud del modelo del terreno Copernicus
  (por la API de Open-Meteo, si se usa la red).
- **Tracks**: grabar por dónde vas (sigue con la pantalla apagada; se guarda cada minuto),
  importar GPX de otras apps, compartirlos y borrarlos. Al tocar uno se abre su **ficha**:
  distancia, tiempo total y en movimiento, velocidad media y ritmo, subida y bajada, altitud
  máxima y mínima y el **perfil de altitud** (se recorre con el dedo). Desde ella, «Ver en el mapa».
  **Seguir un track** (o seguirlo al revés), desde su ficha o su menú: te guía por él con lo que
  queda, el desnivel que falta (↑ ↓) y la hora de llegada al ritmo que llevas; lo andado se pinta
  más claro. Si te sales, la píldora del mapa se pone roja con la distancia y una flecha hacia el
  punto más cercano del track, y el móvil **vibra y suena aunque esté en el bolsillo** (también al
  llegar al final). Antes de llegar al track dice a qué distancia empieza. Se puede seguir un track
  y grabar a la vez.
  **Copia de todo**: guarda todos los tracks y los puntos en un ZIP donde elijas (los datos viven
  dentro de la app y se perderían al desinstalarla).
- **Puntos**: mantén pulsado el mapa (o toca el botón verde para tu posición) y guárdalo con un
  nombre. Al tocar uno: **ir hacia él** (arriba en el mapa sale una flecha que apunta hacia el
  punto con la brújula, la distancia y hacia dónde queda: «1,2 km al NE · a tu derecha», y una
  línea discontinua hasta él), renombrarlo, borrarlo o abrirlo en otra app de mapas. En Tracks
  salen todos, los más cerca primero, con su **altitud** y cuánto hay que subir o bajar desde donde
  estás («Altitud 1.245 m · 230 m más arriba»); se comparten en un GPX; al importar un GPX con puntos
  (`<wpt>`) se añaden.
- **Buscar un sitio** (la lupa, en el móvil y en Android Auto): dirección, pueblo, negocio o monte, con
  el buscador libre Photon (datos de OpenStreetMap; hace falta red). Desde el resultado, ruta hasta allí,
  ir hacia allí o guardarlo como punto.
- **Rutas** («Ruta hasta aquí» en la ficha de un punto): a pie, en bici o en coche, por caminos y
  carreteras, calculadas **sin conexión** dentro de la app con el motor de
  [BRouter](https://github.com/abrensch/brouter) y los datos de OpenStreetMap. La primera vez en una
  zona pregunta y baja su cuadro de datos (5° × 5°, de 20 a 170 MB; en Ajustes → Datos para rutas se ven y se borran).
  Los cuadros bajados se renuevan solos cada semana, con wifi, si OpenStreetMap ha cambiado.
- **Actualizaciones** (en Ajustes): de cuándo son los radares, las cámaras de semáforo, los datos de
  rutas y los mapas guardados, si hay algo nuevo y un botón para bajarlo ya. Solos, una vez al día con
  wifi, se renuevan los radares (cada día), los semáforos (cada semana) y los datos de rutas (cada
  semana); los mapas, al cumplir un año o con «Renovar».
  Antes de empezar se ven en el mapa todas las rutas posibles (hasta cuatro), cada una con su tiempo
  y distancia, para elegir; yendo por una, el botón de las dos flechas enseña las de ese momento. Indicaciones giro a giro en el mapa (sin voz), y
  si te sales (o vas por otro sitio antes de llegar al inicio) calcula otra desde donde estés. En
  coche la hora de llegada sale de lo que prevé BRouter y se ajusta a cómo vas en los últimos minutos; entra por pistas de tierra si por carretera no llega, y si al final no hay camino hasta el
  punto, lo avisa y guía en línea recta. Al empezar a seguir una ruta o un track con conexión, guarda
  los mapas de todo el camino (±500 m) por si más adelante no hay cobertura (en coche con datos del móvil, despacio,
  a 40 KB/s, para no cortar la radio por internet). En coche avisa de los
  radares que hay en la ruta (fijos, tramos y móviles anunciados de la DGT, Cataluña, Euskadi,
  ayuntamientos y OpenStreetMap, vía Radares Anunciados) y de las cámaras de semáforo (OpenStreetMap), con la distancia, el modo y las clases a
  elegir; en el mapa salen como señales (con su límite) yendo a más de 20 km/h o con una ruta en coche;
  en Android Auto, además, la velocidad en una esquina y el mapa con la dirección de la marcha hacia
  arriba (o el norte, a elegir).
- **Android Auto**: de serie el callejero vectorial del IGN (los nombres de las calles, grandes y oscuros para leerlos de reojo, siguen derechos al girar) y, con el botón de capas (pantalla «Mapa»), el topográfico, el satélite y el híbrido, «Usar la red» y norte o dirección arriba; el mapa del IGN en el coche, con tu posición, capas, zoom, arrastrar, el track
  que se graba, los puntos, guardar un punto donde estás, grabar, la tarjeta del destino (flecha,
  distancia y a qué mano queda) el track que se sigue (lo que queda o, fuera de él, hacia dónde volver) y, yendo por una ruta, cada maniobra como en un navegador, con una X roja para pararla. La maniobra (con la calle o la carretera por la que sigues, de OpenStreetMap, si hay red) va también al head-up y al cuadro de instrumentos, y el mapa sale en el cuadro si el coche lo deja. En GrapheneOS necesita Google Play aislado y Android Auto, y
  la app instalada **desde Google Play**: Android Auto no acepta apps de navegación instaladas por otra vía,
  ni siquiera con «Fuentes desconocidas».
- **Mapas sin conexión** (Ajustes → Descargar una zona): bajar una zona (alrededor del centro del mapa o de tu posición, o una sierra
  entera: Guadarrama, Gredos, Picos de Europa, Sierra Nevada…), uno de los mapas o todos, del
  zoom que elijas. Antes dice cuántas teselas son y lo que ocupará; lo bajado no se vuelve a pedir,
  así que repetir una descarga la reanuda. Tope de 100.000 teselas por descarga: el IGN es un
  servicio público. Al empezar a seguir una ruta o un track con red se guardan solos los mapas del
  camino (±500 m): el callejero y el mapa que tengas puesto. Lo que se ve con red también se queda,
  sin tope.
- **Ajustes** (la cuarta pestaña): arriba «Usar la red» y la pantalla encendida; debajo, plegadas y
  con un resumen a la vista, descargar una zona, los mapas guardados, los puntos del mapa (cada grupo
  plegado con cuántos tiene puestos), los avisos de radares, los datos para rutas, las
  actualizaciones y «Acerca de» (versión y atribuciones).

## Compatible con Jarvis

La app tiene una puerta para [Jarvis](https://github.com/baltamir1978/droid-common) (un asistente personal): desde él se puede consultar los puntos guardados, guardar uno, pedir que guíe hasta un punto o hasta un sitio buscado por nombre, seguir un track guardado, grabar un track, ver cómo va la ruta y actualizar radares, datos de rutas y mapas guardados. Es un proveedor de contenido (`JarvisDoor`, sobre `JarvisLink` de droid-common) que sólo contesta a la app del asistente, comprobando su firma; sin ella instalada no hace nada.

## Compilar

```sh
export JAVA_HOME=~/Android/jdk ANDROID_HOME=~/Android/Sdk
./gradlew testDebugUnitTest lintDebug
./gradlew assembleRelease     # app/build/outputs/apk/release/app-release.apk
```

Necesita `../droid-common` clonado al lado (tema y piezas comunes de las apps).

## Mapas y datos

Datos de rutas: © colaboradores de OpenStreetMap (ODbL), preparados por BRouter (MIT). Radares:
[Radares Anunciados](https://geiserx.github.io/radares-anunciados-ha/) (ODbL; DGT, SCT, Euskadi,
ayuntamientos y © colaboradores de OpenStreetMap) y Dirección General de Tráfico (Punto de Acceso Nacional).
Transporte de Madrid: © Consorcio Regional de Transportes de Madrid (datos abiertos), con los nombres
de las estaciones de © colaboradores de OpenStreetMap (ODbL); se rehace con `Tools/transporte_madrid.py`.

© Instituto Geográfico Nacional de España, CC BY 4.0 (la atribución se ve siempre en el mapa).
