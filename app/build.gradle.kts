plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "com.jason.f1pitwall"
    compileSdk = 35
    defaultConfig { applicationId = namespace; minSdk = 26; targetSdk = 35; versionCode = 1; versionName = "0.2"
        val repo = (System.getenv("GITHUB_REPOSITORY") ?: "user/f1-pitwall").split("/")
        buildConfigField("String", "DASH_URL", "\"https://${repo[0].lowercase()}.github.io/${repo[1]}/\"")
    }
    sourceSets { getByName("main") { assets.srcDirs("../web") } }
    buildFeatures { buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies { implementation("com.squareup.okhttp3:okhttp:4.12.0"); implementation("io.getstream:stream-webrtc-android:1.3.9") }
