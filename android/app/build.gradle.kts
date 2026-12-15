plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.bcbriefing.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.bcbriefing.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.1.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

// PC 버전 src/briefing_ui.html이 저장소에 있으면 빌드 시 자동으로 assets에 동기화
val syncPcUiHtml by tasks.registering(Copy::class) {
    val pcUiFile = rootProject.file("../src/briefing_ui.html")
    onlyIf { pcUiFile.exists() }
    from(pcUiFile)
    into(file("src/main/assets"))
}

tasks.named("preBuild") {
    dependsOn(syncPcUiHtml)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)

    // Home Screen Widgets (Jetpack Glance)
    implementation(libs.androidx.glance.appwidget)
    implementation(libs.androidx.glance.material3)

    // Async, JSON & HTTP
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.play.services)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    // Google OAuth AuthorizationClient
    implementation(libs.play.services.auth)

    testImplementation(libs.junit)
    debugImplementation(libs.androidx.ui.tooling)
}
