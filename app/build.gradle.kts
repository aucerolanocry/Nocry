plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// versao do app: sobe junto com a tag do release (ex.: v1.0.0 -> 1.0.0)
val appVersionName = (System.getenv("NOCRY_VERSION")?.trim()?.takeIf { it.isNotEmpty() } ?: "1.3.1").removePrefix("v")
val appVersionCode = System.getenv("NOCRY_VERSION_CODE")?.trim()?.toIntOrNull() ?: 10301

// endereco do servidor das Keys (Cloudflare Worker). Nao e segredo: so diz onde o app confere a key.
// build de PREVIA (so pra tirar print das telas no emulador do CI): pula a key e abre uma tela direto.
// Nunca e publicada: so o workflow prints.yml liga isso.
val preview = System.getenv("NOCRY_PREVIEW") == "1"

val apiUrl = (System.getenv("NOCRY_API")?.trim()?.takeIf { it.isNotEmpty() } ?: "https://nocry.osreaisnocry.workers.dev").trimEnd('/')

android {
    namespace = "com.nocry.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.whatsapp.web"
        minSdk = 26
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName

        ndk { abiFilters.addAll(if (preview) listOf("arm64-v8a", "armeabi-v7a", "x86_64") else listOf("arm64-v8a", "armeabi-v7a")) }
        buildConfigField("boolean", "PREVIEW", preview.toString())
        buildConfigField("String", "API_URL", "\"" + apiUrl + "\"")
        // Sentry (painel de erros do dono).
        // o endereço do painel de erros não é segredo (vai dentro de todo APK e só serve pra mandar erro); o segredo do GitHub, se existir, vale mais
        val sentryDsn = System.getenv("SENTRY_DSN")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "https://5d68efd2e8fab40b625a62d42ad0c72e@o4512501339717632.ingest.us.sentry.io/4512538451968000"
        buildConfigField("String", "SENTRY_DSN", "\"" + sentryDsn + "\"")
        // certificado oficial (proteção contra app pirata): vazio = não confere. Só o build assinado com a chave fixa liga (lá embaixo, no release)
        buildConfigField("String", "CERT_SHA256", "\"\"")
        buildConfigField("String", "SENTRY_ENV", "\"" + (System.getenv("NOCRY_SENTRY_ENV")?.trim() ?: "") + "\"")
        
        // 👇 ADICIONADO AQUI: Puxa o token do repositório privado do GitHub Secrets
    }

    buildFeatures { buildConfig = true }

    // chave fixa: quem baixa uma versao nova instala por cima da antiga.
    // Os dados vem de segredos do GitHub (nunca ficam no repositorio).
    fun env(n: String): String? = System.getenv(n)?.trim()?.takeIf { it.isNotEmpty() }
    val ksPath = env("NOCRY_KEYSTORE")
    val temChave = ksPath != null && file(ksPath).isFile &&
        env("NOCRY_KEYSTORE_PASS") != null &&
        env("NOCRY_KEY_ALIAS") != null &&
        env("NOCRY_KEY_PASS") != null

    signingConfigs {
        if (temChave) {
            create("nocry") {
                storeFile = file(ksPath!!)
                storePassword = env("NOCRY_KEYSTORE_PASS")
                keyAlias = env("NOCRY_KEY_ALIAS")
                keyPassword = env("NOCRY_KEY_PASS")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            // sem chave configurada, assina com a chave de debug (so pra testar)
            signingConfig = if (temChave) signingConfigs.getByName("nocry") else signingConfigs.getByName("debug")
            // proteção contra app pirata: só liga quando assina com a chave fixa (o CI confere se o certificado bate com o APK pronto)
            if (temChave && !preview) {
                val certOficial = (env("NOCRY_CERT_SHA256") ?: (project.findProperty("nocry.cert") as String?) ?: "").trim().lowercase()
                buildConfigField("String", "CERT_SHA256", "\"" + certOficial + "\"")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging {
        jniLibs { useLegacyPackaging = true }
        // org/bouncycastle/pqc: tabelas de criptografia pós-quântica (1,2 MB) que o pareamento do ADB nunca usa
        resources { excludes += listOf("META-INF/*.version", "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "org/bouncycastle/pqc/**", "DebugProbesKt.bin") }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("com.github.MuntashirAkon:sun-security-android:1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("androidx.core:core:1.13.1")
    // SNIPER (só dono): conexão com o Discord (gateway + API)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // QR code do pix
    implementation("com.google.zxing:core:3.5.3")
    // ler o ID da sala no próprio celular (leitor de texto do Google; o modelo vem pelo Google Play Services, o app cresce ~260 KB)
    implementation("com.google.android.gms:play-services-mlkit-text-recognition:19.0.2")
    // painel de erros (so liga com o SENTRY_DSN)
    implementation("io.sentry:sentry-android:8.16.0")
}
