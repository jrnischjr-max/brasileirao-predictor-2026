import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.gms.google-services")
}

val releaseKeystorePath = System.getenv("KEYSTORE_FILE")
val releaseKeystorePassword = System.getenv("KEYSTORE_PASSWORD")
val releaseKeyAlias = System.getenv("KEY_ALIAS")
val releaseKeyPassword = System.getenv("KEY_PASSWORD")
val hasReleaseSigning = !releaseKeystorePath.isNullOrBlank() &&
    !releaseKeystorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank() &&
    file(releaseKeystorePath).exists()

android {
    namespace = "br.com.jrnischjr.brasileiraopredictor"
    compileSdk = 35

    defaultConfig {
        applicationId = "br.com.jrnischjr.brasileiraopredictor"
        minSdk = 24
        targetSdk = 35
        val buildNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 2
        versionCode = 20000 + buildNumber
        versionName = "1.0.$buildNumber"
    }

    // Keystore fixo de debug, versionado no repo como Base64
    // (keystore/debug.p12.b64 — a API do GitHub não aceita enviar o binário):
    // o Gradle decodifica para app/build/debug.keystore.p12 e todas as builds
    // de validação (assembleDebug) usam a mesma assinatura, então o SHA-1
    // registrado no Firebase vale para todas elas e o login com Google
    // funciona no APK mostruário. Só assina builds debug — nunca usar para
    // release. Senhas convencionais ("android"), como no debug keystore
    // padrão do Android.
    val debugKeystoreFile = rootProject.file("app/build/debug.keystore.p12")
    val debugKeystoreB64 = rootProject.file("keystore/debug.p12.b64")
    if (!debugKeystoreFile.exists() && debugKeystoreB64.exists()) {
        debugKeystoreFile.parentFile.mkdirs()
        debugKeystoreFile.writeBytes(
            Base64.getMimeDecoder().decode(debugKeystoreB64.readText())
        )
    }
    if (debugKeystoreFile.exists()) {
        signingConfigs {
            create("debugFixo") {
                storeFile = debugKeystoreFile
                storeType = "PKCS12"
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    if (hasReleaseSigning) {
        signingConfigs {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        getByName("debug") {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            } else if (debugKeystoreFile.exists()) {
                signingConfig = signingConfigs.getByName("debugFixo")
            }
        }
    }

    buildFeatures {
        compose = true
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
    implementation("androidx.core:core-ktx:1.15.0")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")

    implementation("io.coil-kt:coil-compose:2.7.0")

    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-analytics")
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-firestore")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("com.google.android.gms:play-services-auth:21.3.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
