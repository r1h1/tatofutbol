import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Firma: se reutiliza la llave existente de TatoTube (no se crean llaves nuevas). La ruta va en keystore.properties (no se sube a git).
val ks = Properties().apply { rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }

android {
    namespace = "com.tatotv.tv"
    compileSdk = 36
    defaultConfig {
        minSdk = 23                 // Android 6.0+ (TV Xiaomi, Chromecast, Fire TV y teléfonos)
        targetSdk = 36
        versionCode = (System.currentTimeMillis() / 60000).toInt()   // minutos desde 1970: crece en CADA compilación (Google TV no relee ícono ni banner si la versión no cambia)
        versionName = "2.0.0"
        manifestPlaceholders["cleartext"] = "false"
    }
    // 2.0: la app ya NO usa Vercel. Trae la página adentro y corre el «servidor» (api/*.js) dentro del WebView; las descargas y el
    // video salen directo del equipo. Dos variantes del mismo código:
    flavorDimensions += "device"
    productFlavors {
        // TV (actualiza la app que ya está instalada: mismo paquete y misma firma)
        create("tv") {
            dimension = "device"
            applicationId = "com.tatotv.tv"
            buildConfigField("boolean", "TV", "true")
            manifestPlaceholders["orientation"] = "landscape"
        }
        // Teléfono / tableta: diseño de celular, gira la pantalla
        create("mobile") {
            dimension = "device"
            applicationId = "com.tatotv.app"
            buildConfigField("boolean", "TV", "false")
            manifestPlaceholders["orientation"] = "unspecified"
        }
    }
    androidResources { localeFilters += listOf("es") }
    signingConfigs {
        create("release") {
            if (ks.isNotEmpty()) {
                storeFile = file(ks.getProperty("file"))
                storePassword = ks.getProperty("storePassword")
                keyAlias = ks.getProperty("keyAlias")
                keyPassword = ks.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
        // SOLO pruebas: igual que la release pero con el inspector del WebView (chrome://inspect) y paquete .dev
        debug {
            applicationIdSuffix = ".dev"
        }
    }
    buildFeatures { buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    packaging { resources { excludes += listOf("META-INF/**", "kotlin/**", "DebugProbesKt.bin", "**/*.kotlin_builtins") } }
    lint { checkReleaseBuilds = false; abortOnError = false }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }
// Solo androidx.webkit (script al inicio de la página); el resto es el WebView del sistema.
dependencies { implementation("androidx.webkit:webkit:1.12.1") }
