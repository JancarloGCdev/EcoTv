<img src="marca/eco-icono.svg" width="96" alt="Eco">

# Eco

*(antes «TV Espejo»)*

Mira y controla tu Google TV / Android TV desde el celular, **iPhone o
Android** (o cualquier navegador), en casa o desde cualquier lugar. Es como RustDesk, pero hecho
para la TV: sin cuentas, sin instalar nada en el celular y sin servidores
propios.

- **Pantalla en vivo** en el navegador, con **sonido** (TV con Android 10 o
  superior).
- **Control completo:** flechas, OK, atrás, inicio, apps, volumen,
  reproducción, toques y deslizamientos sobre la imagen, escribir texto y
  mandar mensajes que aparecen en la TV.
- **Tu voz en la TV:** mensajes de voz (mantén pulsado el micrófono) y
  **modo karaoke**, que hace sonar tu voz en vivo por los parlantes de la TV,
  encima de la música de otra app. Solo funcionan en
  `ecotv.netlify.app` (https), porque los navegadores no dejan usar el
  micrófono en páginas http.
- **Desde cualquier lugar con ID y contraseña**, como RustDesk: la TV
  muestra un ID de 9 cifras; en el celular abres la página, escribes el ID y
  la contraseña de tu perfil, y listo. Sin registrarte en ningún servicio.
- **Mensajes programados** (una vez o ciertos días) que salen en la TV
  aunque el celular esté apagado, y mensajes que **piden respuesta**: en la
  TV se contesta con el control y la respuesta llega al celular, también
  como **notificación** (en el iPhone, con la página agregada a la pantalla
  de inicio). La TV cifra cada aviso ella misma (Web Push), sin servidor.
- **Varias TVs** en la misma página, como la libreta de AnyDesk: se ve cuáles
  están encendidas y se cambia de una a otra con un toque en el nombre.
- **Bandeja de mensajes en la TV**: todo lo que te mandaron (texto, notas de
  voz, programados y respuestas), filtrado por equipo.
- **Equipos quitados no vuelven solos**: si quitas un equipo de la lista,
  aunque sepa la contraseña tiene que esperar a que lo acepten en la TV
  (con límites contra el abuso: una solicitud a la vez, espera creciente tras
  cada rechazo). El PIN cambia solo para que el enlace viejo no sirva.
- **Arranca sola** al encender la TV.
- **No estorba:** la TV solo captura la pantalla mientras alguien mira
  desde el celular, así que el aviso de "compartiendo pantalla" desaparece
  cuando nadie está conectado.

> Probado en una Kalley 50G400M (Google TV, Android 14). Debería funcionar
> en cualquier TV con Android TV 7 o superior.

## Cómo se usa

### En casa

1. En el celular, abre el navegador en `http://IP-DE-LA-TV:8080` (la TV la muestra
   en pantalla, con un código QR).
2. Escribe el PIN de 6 números que aparece en la TV.
3. Toca el botón de persona (arriba a la derecha) y **crea tu perfil**
   (usuario y contraseña). Con eso el celular queda recordado y ya puedes
   entrar desde fuera.
4. Para tenerla como una app: en iPhone, *Compartir → Agregar a inicio*; en
   Android (Chrome), *menú ⋮ → Agregar a la pantalla principal*.

### Desde cualquier lugar

1. Abre **https://ecotv.netlify.app** (o toca, en
   casa, el enlace "Fuera de casa" que aparece en el control).
2. Escribe el **ID de la TV** (paso 4 de la app en la TV) y la **contraseña
   de tu perfil**.
3. *Agregar a pantalla de inicio*: la próxima vez entra directo.

Hay una copia de respaldo en
<https://jancarlogcdev.github.io/TVMirrorToIphone/>. Cada dirección recuerda sus
propios datos: si cambias de una a otra, tienes que entrar de nuevo.

La calidad **Alta** (H.264) necesita un navegador actualizado (en iPhone, iOS
16.4 o superior) y se usa automáticamente fuera de casa. En casa solo se
permite la calidad **Ligera** (JPEG), porque la página de la TV no es HTTPS.

## Cómo funciona

```
 TV (app Eco)                                              Celular (navegador)
  ├─ servidor web :8080 (página + WebSocket)  ◄── en casa ──►  control
  ├─ captura bajo demanda (MediaProjection → H.264/JPEG)
  ├─ audio (AudioPlaybackCapture → PCM 24 kHz)
  ├─ control (servicio de accesibilidad)
  └─ libtvespejo_tsnet.so (Go)
       └─ p2p: ID + contraseña ── WebRTC directo, cifrado ──►  página en Netlify
```

### El acceso con ID (P2P)

Para encontrarse, la TV y el celular usan un **servidor MQTT público**
(`broker.emqx.io`, con `broker.hivemq.com` de respaldo) solo como buzón para
intercambiar los datos de conexión. Después hablan **directo por WebRTC**
(DTLS), sin pasar la imagen por ningún servidor.

Lo que se deja en el buzón va cifrado y autenticado:

- La TV tiene una clave propia (ECDH P-256) y publica su parte pública.
- Al guardar el perfil, la TV calcula `K = PBKDF2-SHA256(contraseña, ID,
  100 000 vueltas)`; la contraseña no sale nunca de los equipos.
- El celular cifra su oferta con AES-GCM usando una clave que mezcla ECDH
  (clave temporal del celular + clave de la TV) y `K`. Solo quien sabe la
  contraseña puede generar una oferta que la TV acepte, y solo la TV puede
  leerla y contestar.
- Contra repeticiones: hora con margen de 2 minutos y sesiones de un solo
  uso.
- Ya conectado, la página pide un token de dispositivo igual que en casa,
  así que cerrar sesión o cambiar la contraseña desconecta a todos.

Quien solo mire el buzón no puede probar contraseñas por su cuenta: le
falta la clave privada de la TV, así que cada intento tiene que pasar por
la TV, que los limita.

### Contra quien intenta adivinar

| Entrada | Límite |
|---|---|
| PIN o perfil en casa | 5 fallos desde un mismo equipo bloquean 1 minuto |
| ID y contraseña | 10 fallos en un minuto bloquean 2 minutos |

Si siguen fallando, cada bloqueo dura el doble (hasta 1 hora) y la TV
muestra un aviso en pantalla. Tras una hora sin fallos se vuelve a empezar.
Las contraseñas nuevas deben tener 8 caracteres o más, no pueden ser solo
números ni de las más usadas (`password123`, `P@ssw0rd`, `12345678`,
`qwerty`…). No hay base de datos ni inteligencia artificial, así que no
hay inyección SQL ni de prompt posible.

Más o menos 1 de cada 10 redes (algunas redes de empresa o datos móviles
con NAT estricto) no permiten la conexión directa. En ese caso prueba
con otra red (wifi o datos).

### Tailscale

Las primeras versiones usaban Tailscale para salir de casa. Ya no hace falta
y se quitó de la pantalla de la TV; el código sigue en `tsnet/` y
`RemoteAccess.kt` por si alguien quiere retomarlo.

## ¿En qué televisores funciona?

| Equipo | ¿Funciona? |
| --- | --- |
| **Google TV** (teles y cajitas) | Sí. Probada en un Kalley con Android 14 |
| **Android TV** 7.0 o superior (teles y cajitas) | Debería: usa lo mismo que Google TV, pero no se ha probado en cada marca |
| **Fire TV** con Fire OS (basado en Android) | Quizás, sin probar. Es posible que haya que activar el control desde un PC |
| Fire TV con Vega OS | No: no instala apps de Android |
| Samsung (Tizen), LG (webOS), Roku, Apple TV, VIDAA | No: no usan Android |

- Hace falta un procesador ARM (32 o 64 bits), que es lo que traen casi todos.
- El **sonido de la TV en el celular** y el espejo completo necesitan
  Android 10 o superior; en versiones anteriores solo hay imagen y control.
- **Desde el celular** no se instala nada: vale cualquier iPhone, Android o
  PC con un navegador actualizado.

## Descargar (sin PC)

La APK **es** el instalador: un solo archivo, no hay otro programa aparte. El
código de Downloader solo es un atajo que descarga la última APK de este
repositorio y abre la ventana de instalación de Android. Al terminar puedes
borrar el archivo descargado (Downloader lo ofrece); la app queda instalada.
Para actualizar se repite lo mismo: se instala encima y conserva tus datos.

En la TV, con la app **Downloader** (de AFTVnews, en Google Play):

1. Permite que Downloader instale apps: *Configuración → Apps → Seguridad
   y restricciones → Fuentes desconocidas → Downloader*.
2. En Downloader escribe el código **`1566089`** (o la dirección
   `ecotv.netlify.app/descargar`). Los dos llevan a la
   última versión publicada en
   [Releases](https://github.com/JancarloGCdev/TVMirrorToIphone/releases/latest).
3. Instala y abre **Eco**: activa el control en Accesibilidad (paso 1),
   pulsa *Iniciar* y acepta el aviso para compartir la pantalla (paso 2), y
   escanea el código QR con el celular (paso 3).

Instalada así, Android pide aceptar el aviso de compartir pantalla al
iniciar y tras reiniciar la TV; la captura queda activa mientras tanto. Con
la instalación por PC (abajo) no hace falta aceptar nada y la TV solo
captura mientras alguien mira.

## Instalar desde una PC

Necesitas una PC con:

- JDK 17
- Android SDK (platform 34, build-tools)
- Go 1.24 o superior (para el ayudante de red)
- `adb`

1. Clona el repositorio y crea `local.properties` con
   `sdk.dir=C:\\ruta\\al\\android-sdk`.
2. Ejecuta **`GENERAR-APK.bat`** (Windows). Compila el ayudante en Go para
   `arm` y `arm64` y luego la APK. Queda en `APK\TV-Espejo.apk`.
3. En la TV: *Configuración → Sistema → Opciones de desarrollador →
   Depuración por USB / inalámbrica*. Anota la IP.
4. Ejecuta **`INSTALAR-EN-TV.bat IP-DE-LA-TV`**. Instala la APK y concede
   los permisos (captura sin preguntar, audio, accesibilidad, inicio al
   encender). Acepta en la TV el aviso de depuración.

Después puedes apagar la depuración: los permisos quedan guardados.

## Limitaciones

- **Netflix, Disney+, Prime Video y otras apps con DRM se ven en negro.**
  Android bloquea su captura; ninguna app puede evitarlo.
- Algunas apps no permiten capturar su audio.
- En el karaoke la voz llega con un pequeño retraso (unos 0,1 a 0,3 s por
  Wi-Fi). Si el celular está muy cerca de la TV puede sonar un pitido
  (acople): aléjate o baja el volumen.
- En la red de casa la conexión es HTTP sin cifrar (protegida por PIN o
  perfil). No abras el puerto 8080 en el router: para salir de casa usa el
  ID.

## Archivos

| Archivo | Qué hace |
|---|---|
| `Hub.kt` | Mantiene el servidor y pide la captura solo cuando alguien mira |
| `CaptureService.kt` | Servicio en primer plano que sostiene la captura |
| `ScreenStreamer.kt` | Pantalla virtual y reparto de imagen y audio |
| `H264Encoder.kt` / `JpegGrabber.kt` / `AudioCapture.kt` | Codificadores |
| `StreamServer.kt` | HTTP/WebSocket en el puerto 8080, PIN, perfiles y tokens |
| `Auth.kt` | Perfil, tokens de dispositivo y clave del acceso con ID |
| `P2PAccess.kt` | Arranca y vigila el acceso con ID |
| `RemoteAccess.kt` | Tailscale (ya no se muestra en la app) |
| `ControlService.kt` / `Controller.kt` | Accesibilidad: teclas, toques, texto |
| `MessageOverlay.kt` | Mensajes en la pantalla de la TV |
| `MainActivity.kt` | Pantalla de la app en la TV (pasos 1 a 4) |
| `tsnet/` | Ayudante en Go: `p2p` (MQTT + WebRTC con Pion) y `tailscale` (tsnet) |
| `app/src/main/assets/web/` | La página del celular (también se publica en Netlify y GitHub Pages) |

## Licencia

[MIT](LICENSE): puedes usar, modificar, compartir y hacer fork de este
proyecto, también con fines comerciales, siempre que conserves el aviso de
autoría y la licencia.

Se entrega **tal cual, sin garantía**: los autores no responden por daños ni
por el uso que se le dé. Úsalo solo en televisores tuyos o con permiso de su
dueño, y respeta las condiciones de las apps y contenidos que muestres.

Usa librerías de terceros, cada una con su propia licencia:
[NanoHTTPD](https://github.com/NanoHttpd/nanohttpd) (BSD-3-Clause),
[ZXing](https://github.com/zxing/zxing) (Apache-2.0),
[Pion WebRTC](https://github.com/pion/webrtc) (MIT),
[coder/websocket](https://github.com/coder/websocket) (ISC) y
[Tailscale](https://github.com/tailscale/tailscale) (BSD-3-Clause).
