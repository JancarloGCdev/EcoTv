plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.tvespejo"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.tvespejo"
        minSdk = 24
        targetSdk = 34
        versionCode = 37
        versionName = "0.14.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Uso personal: la release se firma con la clave debug del equipo
            // que compila, asi gradlew assembleRelease ya deja la APK instalable.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    // El ayudante de Tailscale (tsnet/) va como lib*.so y se ejecuta como
    // programa: Android solo lo deja ejecutable si se extrae al instalar.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("org.nanohttpd:nanohttpd-websocket:2.3.1")
    implementation("com.google.zxing:core:3.5.3")
    // Para que Calco deje fijo el permiso de pantalla usando la depuración de la propia TV.
    implementation("dev.mobile:dadb:1.2.9") {
        // La librería trae por error sus herramientas de pruebas: no van en la app.
        exclude(group = "org.junit.jupiter"); exclude(group = "org.junit.platform"); exclude(group = "junit")
        exclude(group = "org.opentest4j"); exclude(group = "org.apiguardian"); exclude(group = "com.google.truth")
    }
    // Para recibir la pantalla del iPhone.
    implementation("com.googlecode.plist:dd-plist:1.28")
    implementation("net.i2p.crypto:eddsa:0.3.0")
    testImplementation("junit:junit:4.13.2")
}
