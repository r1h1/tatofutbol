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
        applicationId = "com.tatotv.tv"
        minSdk = 23                 // Android TV 6.0+ (Xiaomi, Chromecast, Fire TV)
        targetSdk = 36
        versionCode = 4
        versionName = "1.3.0"
        buildConfigField("String", "HOME", "\"https://tatotv.vercel.app/\"")
        manifestPlaceholders["cleartext"] = "false"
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
        // SOLO pruebas: abre el servidor local de la Mac (tools/dev.mjs) para probar cambios en la TV antes de subirlos a Vercel
        debug {
            applicationIdSuffix = ".dev"
            buildConfigField("String", "HOME", "\"http://192.168.0.11:3300/\"")
            manifestPlaceholders["cleartext"] = "true"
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
