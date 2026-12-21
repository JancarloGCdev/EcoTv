@echo off
rem ===========================================================================
rem  INSTALAR-EN-TV.bat  -  Instala TV Espejo en la TV y deja todo listo para
rem  que arranque sola al encenderla. Solo hace falta correrlo UNA vez (y de
rem  nuevo solo si reinstalas la app desde cero).
rem
rem  Antes, en la TV: Configuracion > Sistema > Opciones de desarrollador >
rem  "Depuracion por USB" activada (y anota la IP de la TV).
rem  Uso:  INSTALAR-EN-TV.bat 192.168.1.50   (o doble clic y te la pide)
rem ===========================================================================
setlocal EnableExtensions
cd /d "%~dp0"

if not defined ANDROID_TOOLS set "ANDROID_TOOLS=%USERPROFILE%\android-tools"
if not defined ANDROID_HOME if exist "%ANDROID_TOOLS%\sdk" set "ANDROID_HOME=%ANDROID_TOOLS%\sdk"
set "ADB=%ANDROID_HOME%\platform-tools\adb.exe"
if not exist "%ADB%" set "ADB=adb"

set "PKG=com.tvespejo"
set "SVC=com.tvespejo/com.tvespejo.ControlService"
set "APK=%~dp0APK\TV-Espejo.apk"
if not "%~2"=="" set "APK=%~2"

set "TV=%~1"
if "%TV%"=="" set /p "TV=IP de la TV (ej. 192.168.1.50): "
if "%TV%"=="" goto :error
echo %TV% | find ":" >nul || set "TV=%TV%:5555"

if not exist "%APK%" (
  echo  No encuentro %APK%. Corre primero GENERAR-APK.bat
  goto :error
)

echo.
echo  1/6  Conectando con %TV% ...
echo       Si en la TV aparece "Permitir depuracion?", marca "Permitir siempre" y acepta.
"%ADB%" connect %TV%
"%ADB%" -s %TV% wait-for-device || goto :error

echo  2/6  Instalando la APK ...
"%ADB%" -s %TV% install -r "%APK%" || goto :error

echo  3/6  Permisos de captura de pantalla y sonido sin preguntar ...
"%ADB%" -s %TV% shell appops set %PKG% PROJECT_MEDIA allow
"%ADB%" -s %TV% shell pm grant %PKG% android.permission.RECORD_AUDIO >nul 2>&1

echo  4/6  Permiso para abrirse sola al encender (superposicion) ...
"%ADB%" -s %TV% shell appops set %PKG% SYSTEM_ALERT_WINDOW allow
"%ADB%" -s %TV% shell dumpsys deviceidle whitelist +%PKG% >nul 2>&1

echo  5/6  Activando el control (accesibilidad) ...
set "CUR="
for /f "delims=" %%a in ('call "%ADB%" -s %TV% shell settings get secure enabled_accessibility_services') do set "CUR=%%a"
if "%CUR%"=="" set "CUR=null"
echo %CUR% | find /i "%SVC%" >nul
if not errorlevel 1 (
  set "NUEVO=%CUR%"
) else if /i "%CUR%"=="null" (
  set "NUEVO=%SVC%"
) else (
  set "NUEVO=%CUR%:%SVC%"
)
"%ADB%" -s %TV% shell settings put secure enabled_accessibility_services "%NUEVO%"
"%ADB%" -s %TV% shell settings put secure accessibility_enabled 1

echo  6/6  Abriendo TV Espejo en la TV ...
"%ADB%" -s %TV% shell am start -n %PKG%/.MainActivity >nul

echo.
echo  LISTO. En la TV veras la direccion y el PIN.
echo  En el iPhone abre Safari en  http://%TV::5555=%:8080
echo  Ya puedes apagar "Depuracion por USB" si quieres: los permisos quedan guardados.
echo.
if not defined INSTALAR_SIN_PAUSA pause
exit /b 0

:error
echo.
echo  Algo fallo. Revisa que la TV este encendida, en la misma red y con la depuracion activada.
if not defined INSTALAR_SIN_PAUSA pause
exit /b 1
