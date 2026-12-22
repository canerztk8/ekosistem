import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Yayın imzası: android/keystore.properties dosyası varsa sürüm derlemesi onunla imzalanır.
// Dosya ve anahtar depoya girmez (.gitignore); yedeği android/keystore/BACKUP.txt içinde açıklanır.
val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
val hasReleaseKey = keystoreProperties.getProperty("storeFile") != null

android {
    namespace = "com.caner.ekosistem"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.caner.ekosistem"
        minSdk = 29
        targetSdk = 35
        versionCode = 3
        versionName = "0.3.0"
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Anahtar yoksa sürüm derlemesi imzasız kalır ve dağıtılamaz.
            signingConfig = if (hasReleaseKey) signingConfigs.getByName("release") else null
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        // JVM birim testlerinde Android çağrıları (ör. PDFBox'ın android.util.Log kullanımı) hata
        // yerine varsayılan değer döner; böylece saf Kotlin PDF üretimi bilgisayarda test edilir.
        unitTests.isReturnDefaultValues = true
        // Ekran testleri (Robolectric) uygulamanın kaynaklarını ve manifestini kullanır.
        unitTests.isIncludeAndroidResources = true
    }

    packaging {
        resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// PDFBox-Android yazı tipi kaynaklarını (CMap, glyph listeleri) AAR'ın assets/ klasöründen çıkarıp
// birim testlerinin sınıf yoluna ekler; telefonda aynı dosyaları PDFBoxResourceLoader.init yükler.
val pdfboxAar: Configuration by configurations.creating

val extractPdfboxAssets by tasks.registering(Sync::class) {
    description = "Extracts PDFBox-Android resources (assets/) onto the unit test classpath."
    from(pdfboxAar.elements.map { aarFiles -> aarFiles.map { project.zipTree(it) } }) {
        include("assets/com/tom_roush/**")
        // Sınıf yolu kökü assets/ olmalı: com/tom_roush/... kaynak olarak bulunur.
        eachFile { relativePath = RelativePath(true, *relativePath.segments.drop(1).toTypedArray()) }
        includeEmptyDirs = false
    }
    into(layout.buildDirectory.dir("pdfbox-test-assets"))
}

dependencies {
    // compileSdk 35 ile uyumlu, kararlı sürümler (daha yeniler compileSdk 36+ ister).
    val composeBom = platform("androidx.compose:compose-bom:2025.05.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.78.1")

    // Kamera (uygulama içi) ve belge tarayıcı. Sürümler compileSdk 35 ile uyumlu olanlar.
    val camerax = "1.4.2"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    // Taranmış sayfaların aranabilir PDF olarak yazılması (görünmez metin katmanı için gömülü yazı tipi).
    // Kütüphanenin getirdiği eski BouncyCastle 1.72 (bcprov/bcutil/bcpkix), uygulamanın kullandığı jdk18on
    // sürümüyle aynı sınıfları içerdiği için tümüyle dışlanır; PDF yazımı için gerekmezler.
    implementation("com.tom-roush:pdfbox-android:2.0.27.0") {
        exclude(group = "org.bouncycastle")
    }
    // Aynı kütüphanenin AAR'ı birim testlerinde kaynak dosyalarını çıkarmak için (bkz. extractPdfboxAssets).
    pdfboxAar("com.tom-roush:pdfbox-android:2.0.27.0")
    // Metin tanıma (Latin alfabeleri, Türkçe dahil); model uygulamanın içinde, çevrimdışı çalışır.
    implementation("com.google.mlkit:text-recognition:16.0.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    // Ekranları ve servisleri emülatörsüz, gerçek Android sınıflarıyla çalıştırır.
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation(composeBom)
    testImplementation("androidx.compose.ui:ui-test-junit4")
}

// Çapraz uyum denemeleri (InteropTest) bu özelliklerle açılır; bkz. InteropTest.kt
tasks.withType<Test>().configureEach {
    // Robolectric'in kullandığı Conscrypt (Android'in TLS kitaplığı) InetAddress'in içine erişir.
    jvmArgs("--add-opens=java.base/java.net=ALL-UNNAMED")
    systemProperty("eks.interop", System.getProperty("eks.interop") ?: "")
    systemProperty("eks.rustExe", System.getProperty("eks.rustExe") ?: "")
    systemProperty("eks.dir", System.getProperty("eks.dir") ?: "")
}

// PDFBox-Android yazı tipi kaynaklarını AAR'ın assets/ klasöründen okur (telefonda
// PDFBoxResourceLoader.init ile). JVM testinde aynı dosyalar sınıf yoluna eklenir. AGP test görevinin
// sınıf yolunu kendisi kurduğu için bu ekleme değerlendirme sonrasında yapılır.
afterEvaluate {
    tasks.withType<Test>().configureEach {
        dependsOn(extractPdfboxAssets)
        classpath += files(extractPdfboxAssets)
    }
}
