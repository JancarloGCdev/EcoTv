## Instalar en una Google TV / Android TV con Downloader

1. En la TV instala **Downloader** (de AFTVnews) desde Google Play.
2. Permite que Downloader instale apps: *Configuración → Apps → Seguridad y
   restricciones → Fuentes desconocidas → Downloader* (activado).
3. Abre Downloader y escribe esta dirección:
   `jancarlogcdev.github.io/TVMirrorToIphone/descargar`
   (o la directa: `https://github.com/JancarloGCdev/TVMirrorToIphone/releases/latest/download/TV-Espejo.apk`).
4. Instala **TV Espejo** y ábrela. Sigue los pasos de la pantalla:
   - **Paso 1:** *Abrir Accesibilidad* y activa «TV Espejo (control remoto)».
   - **Paso 2:** *Iniciar* y acepta el aviso para compartir la pantalla
     (y el permiso de audio, si lo pide, para oír la TV en el celular).
   - **Paso 3:** escanea el código QR con el iPhone y crea tu perfil.
   - **Fuera de casa:** abre `jancarlogcdev.github.io/TVMirrorToIphone`,
     escribe el ID de tu TV y la contraseña de tu perfil.

Instalada así (sin adb), Android pide aceptar el aviso de compartir pantalla
al iniciar y después de reiniciar la TV; mientras tanto la captura queda activa.
Con `INSTALAR-EN-TV.bat` (adb) no hace falta aceptar nada: ver el README.

La APK está firmada con una clave de desarrollo; si ya tenías una versión
instalada por otro camino y no deja actualizar, desinstálala primero.
