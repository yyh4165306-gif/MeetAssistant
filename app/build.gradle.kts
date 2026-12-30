plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Release signing is injected by CI as environment variables. Local builds fall
// back to the debug signing config so `assembleRelease` still works.
val releaseKeystorePath: String? = System.getenv("SIGNING_KEYSTORE_PATH")
val cloudBaseUrl: String =
    (project.findProperty("cloudBaseUrl") as String?)?.trimEnd('/')
        ?: "http://192.168.1.23:20000"
val escapedCloudBaseUrl: String = cloudBaseUrl.replace("\\", "\\\\").replace("\"", "\\\"")

android {
    namespace = "com.yyh.aimeeting"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.yyh.aimeeting"
        minSdk = 31
        targetSdk = 35
        versionCode = (project.findProperty("appVersionCode") as String?)?.toIntOrNull() ?: 1
        versionName = (project.findProperty("appVersionName") as String?) ?: "0.1.0"
        vectorDrawables { useSupportLibrary = true }
        // Target device is Galaxy S23 Ultra; the sherpa-onnx AAR ships every ABI and is large.
        ndk { abiFilters += "arm64-v8a" }
    }

    flavorDimensions += "edition"
    productFlavors {
        // 本地推理调试版（debug 分支使用）：保留完整本地模型/离线推理界面。
        create("local") {
            dimension = "edition"
            buildConfigField("String", "APP_EDITION", "\"local\"")
            buildConfigField("String", "CLOUD_BASE_URL", "\"$escapedCloudBaseUrl\"")
        }
        // 云端正式版（release 分支使用）：独立包名，iOS 风格极简界面。
        create("cloud") {
            dimension = "edition"
            applicationIdSuffix = ".cloud"
            buildConfigField("String", "APP_EDITION", "\"cloud\"")
            buildConfigField("String", "CLOUD_BASE_URL", "\"$escapedCloudBaseUrl\"")
        }
    }

    signingConfigs {
        if (!releaseKeystorePath.isNullOrBlank()) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.findByName("release")
                ?: signingConfigs.getByName("debug")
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
        aidl = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Open-source Markdown renderer (Apache-2.0) with GFM table support.
    implementation("io.noties.markwon:core:4.6.2")
    implementation("io.noties.markwon:ext-tables:4.6.2")

    // On-device streaming ASR. The AAR bundles onnxruntime; do not add it separately.
    implementation("com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v2.0.3@aar")
    implementation("org.apache.commons:commons-compress:1.28.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
