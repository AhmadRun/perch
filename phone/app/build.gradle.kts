import java.util.Properties

// The release key stays outside this folder. Without it the release APK is built unsigned.
val signing = Properties().apply {
    val f = File(System.getProperty("user.home"), ".config/perch-signing/signing.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
plugins { id("com.android.application"); id("org.jetbrains.kotlin.plugin.compose") }
android {
    namespace = "io.github.ahmadrun.perch"
    compileSdk = 36
    defaultConfig { applicationId = "io.github.ahmadrun.perch"; minSdk = 31; targetSdk = 36; versionCode = 10202; versionName = "1.2.2" }
    if (!signing.isEmpty) signingConfigs.create("release") {
        storeFile = file(signing.getProperty("file")); storePassword = signing.getProperty("password")
        keyAlias = signing.getProperty("alias"); keyPassword = signing.getProperty("password")
    }
    buildTypes { release { isMinifyEnabled = false; signingConfig = signingConfigs.findByName("release") } }
    buildFeatures { compose = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    // F-Droid asks for no Google dependency block in the APK.
    dependenciesInfo { includeInApk = false; includeInBundle = false }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}
