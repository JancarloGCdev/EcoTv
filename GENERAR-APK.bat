@echo off
rem ===========================================================================
rem  GENERAR-APK.bat  -  Compila la APK de TV Espejo (doble clic y listo).
rem  Usa el JDK, SDK y Go de %USERPROFILE%\android-tools (o
rem  las variables ANDROID_TOOLS / JAVA_HOME / ANDROID_HOME si ya existen).
rem  Resultado:  APK\TV-Espejo.apk  (+ copia con fecha)  y  APK\ultimo-build.log
rem ===========================================================================
setlocal EnableExtensions
cd /d "%~dp0"
set "RAIZ=%CD%"

if not defined ANDROID_TOOLS set "ANDROID_TOOLS=%USERPROFILE%\android-tools"
if not defined JAVA_HOME if exist "%ANDROID_TOOLS%\jdk\bin\java.exe" set "JAVA_HOME=%ANDROID_TOOLS%\jdk"
if not defined JAVA_HOME for /d %%j in ("C:\Program Files\Eclipse Adoptium\jdk-17*") do set "JAVA_HOME=%%~fj"
if not defined ANDROID_HOME if exist "%ANDROID_TOOLS%\sdk" set "ANDROID_HOME=%ANDROID_TOOLS%\sdk"
if not defined ANDROID_SDK_ROOT set "ANDROID_SDK_ROOT=%ANDROID_HOME%"

if not exist "%RAIZ%\APK" mkdir "%RAIZ%\APK"
set "LOG=%RAIZ%\APK\ultimo-build.log"
> "%LOG%" echo GENERAR-APK TV Espejo  %DATE% %TIME%

echo.
echo  TV Espejo - generar APK
echo  JDK: %JAVA_HOME%
echo  SDK: %ANDROID_HOME%
echo  Registro: %LOG%
echo.

if not exist "%JAVA_HOME%\bin\java.exe" (
  echo  ERROR: no encuentro Java en "%JAVA_HOME%". Revisa ANDROID_TOOLS o JAVA_HOME.
  goto :fin_error
)
if not exist "%ANDROID_HOME%\platforms" (
  echo  ERROR: no encuentro el SDK de Android en "%ANDROID_HOME%".
  goto :fin_error
)

rem --- Acceso desde fuera de casa: ayudante de Tailscale en Go (carpeta tsnet) ---
rem Busca Go en ANDROID_TOOLS\go o en el PATH. Sin Go, la APK sale sin acceso remoto.
set "GO_EXE="
if exist "%ANDROID_TOOLS%\go\bin\go.exe" set "GO_EXE=%ANDROID_TOOLS%\go\bin\go.exe"
if not defined GO_EXE for %%g in (go.exe) do if not "%%~$PATH:g"=="" set "GO_EXE=%%~$PATH:g"
if not defined GO_EXE (
  echo  AVISO: no encontre Go. La APK saldra SIN acceso desde fuera de casa.
  echo         Instala Go desde https://go.dev/dl y vuelve a compilar.
  goto :android
)
echo  Compilando el acceso remoto con Go (la primera vez descarga Tailscale)...
set "JNI=%RAIZ%\app\src\main\jniLibs"
pushd "%RAIZ%\tsnet"
setlocal
set "CGO_ENABLED=0"
set "GOOS=linux"
set "GOFLAGS=-mod=mod"
set "GOARCH=arm"
set "GOARM=7"
"%GO_EXE%" build -trimpath -tags ts_omit_logtail -ldflags="-s -w" -o "%JNI%\armeabi-v7a\libtvespejo_tsnet.so" . >> "%LOG%" 2>&1
if errorlevel 1 goto :go_error
set "GOARCH=arm64"
"%GO_EXE%" build -trimpath -tags ts_omit_logtail -ldflags="-s -w" -o "%JNI%\arm64-v8a\libtvespejo_tsnet.so" . >> "%LOG%" 2>&1
if errorlevel 1 goto :go_error
endlocal
popd
goto :android

:go_error
endlocal
popd
echo  ERROR: fallo la compilacion del acceso remoto. Mira el final de %LOG%
goto :fin_error

:android
echo  Compilando con gradlew assembleRelease (la primera vez tarda varios minutos)...
call "%RAIZ%\gradlew.bat" assembleRelease >> "%LOG%" 2>&1
if errorlevel 1 (
  echo  ERROR: fallo la compilacion. Mira el final de %LOG%
  goto :fin_error
)

set "SALIDA=%RAIZ%\app\build\outputs\apk\release\app-release.apk"
if not exist "%SALIDA%" (
  echo  ERROR: no aparecio %SALIDA%
  goto :fin_error
)
for /f %%f in ('powershell -NoProfile -Command "Get-Date -Format yyyy-MM-dd_HHmm"') do set "FECHA=%%f"
copy /y "%SALIDA%" "%RAIZ%\APK\TV-Espejo.apk" >nul
copy /y "%SALIDA%" "%RAIZ%\APK\TV-Espejo_%FECHA%.apk" >nul

echo.
echo  LISTO: %RAIZ%\APK\TV-Espejo.apk
echo  Para instalarla en la TV: INSTALAR-EN-TV.bat
if not defined GENERAR_APK_SIN_PAUSA start "" "%RAIZ%\APK"
goto :fin

:fin_error
echo.
if not defined GENERAR_APK_SIN_PAUSA pause
exit /b 1

:fin
echo.
if not defined GENERAR_APK_SIN_PAUSA pause
exit /b 0
