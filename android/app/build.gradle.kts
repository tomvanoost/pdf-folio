import java.util.Properties
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The built-in Gemini key lives in local.properties (not shared in the source zip).
// It is stored lightly scrambled so it is not a plain string in the APK.
val geminiKey: String = run {
    val f = rootProject.file("local.properties")
    val props = Properties()
    if (f.exists()) f.inputStream().use { props.load(it) }
    props.getProperty("gemini.key", "")
}
fun scramble(k: String) = k.toByteArray().mapIndexed { i, b -> (b.toInt() xor (0x5A + i * 7) and 0xFF) }.joinToString(",")
val nutrientKey: String = run {
    val f = rootProject.file("local.properties")
    val props = Properties()
    if (f.exists()) f.inputStream().use { props.load(it) }
    props.getProperty("nutrient.key", "")
}
val geminiKeyScrambled: String = geminiKey.toByteArray().mapIndexed { i, b -> (b.toInt() xor (0x5A + i * 7) and 0xFF) }
    .joinToString(",")

android {
    namespace = "app.pdffolio"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.pdffolio"
        minSdk = 26
        // free neural voices (Piper via sherpa-onnx) ship native code: phones are ARM
        targetSdk = 35
        versionCode = 26
        versionName = "1.17.1"
        buildConfigField("int[]", "AI_KEY", "{${geminiKeyScrambled}}")
        buildConfigField("int[]", "NUTRIENT_KEY", "{${scramble(nutrientKey)}}")
    }

    // Release signing is read from local.properties or environment variables,
    // never from source: signing.storeFile, signing.storePassword,
    // signing.keyAlias, signing.keyPassword (or SIGNING_STORE_FILE, ...).
    // Without them the release build is left unsigned.
    val signingProps = Properties().apply {
        val f = rootProject.file("local.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    fun signing(name: String, env: String): String? =
        signingProps.getProperty("signing.$name") ?: System.getenv(env)
    val storePath = signing("storeFile", "SIGNING_STORE_FILE")
    if (storePath != null && rootProject.file(storePath).exists()) {
        signingConfigs {
            create("release") {
                storeFile = rootProject.file(storePath)
                storePassword = signing("storePassword", "SIGNING_STORE_PASSWORD")
                keyAlias = signing("keyAlias", "SIGNING_KEY_ALIAS")
                keyPassword = signing("keyPassword", "SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // free neural voices (Piper via sherpa-onnx): the Kotlin bridge is in the source,
    // the native engine is downloaded by the app on first use (see VoiceEngine)
    implementation("org.apache.commons:commons-compress:1.27.1")
    // MP3 encoding in pure Java (a port of LAME) for audiobooks
    implementation("de.sciss:jump3r:1.0.5")
    // playing audiobooks (also with the screen off, with notification controls)
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-session:1.5.1")
    // Google sign-in for Google Drive (saving PDFs, collaborating, Shared PDFs)
    implementation("com.google.android.gms:play-services-auth:21.3.0")
}

android.testOptions.unitTests.isIncludeAndroidResources = true
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
tasks.withType<Test>().configureEach {
    systemProperty("roborazzi.test.record", "true")
    systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
}
dependencies {
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.32.2")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.32.2")
}
tasks.withType<Test>().configureEach {
    System.getenv("GEMINI_KEY")?.let { systemProperty("gemini.key", it) }
    System.getenv("NUTRIENT_LIVE")?.let { systemProperty("nutrient.live", it) }
}
