plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Build in the unsigned cloud job. The signer never executes this task and no
// signing key is available to the native compiler. Provenance ships in assets.
val prepareLibbox by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    commandLine("bash", "scripts/build_libbox_minimal.sh")
    inputs.files(rootProject.file("scripts/build_libbox_minimal.sh"),
        rootProject.file("scripts/isolate_libbox_aar.py"))
    // The script validates both recipe and AAR SHA on every invocation. Do not
    // declare these externally restored cache files as Gradle-generated output:
    // stale-output cleanup otherwise removes them before the first task run,
    // causing a second native build after the workflow already verified it.
}
tasks.named("preBuild").configure { dependsOn(prepareLibbox) }

val standaloneBeta = providers.gradleProperty("standaloneBeta").orNull == "true"

android {
    namespace = "xyz.wraithnet.phantom"
    compileSdk = 35

    defaultConfig {
        applicationId = if (standaloneBeta) "xyz.wraithnet.phantom.beta" else "xyz.wraithnet.phantom"
        minSdk = 26
        targetSdk = 35
        versionCode = 104
        versionName = "0.3.77"
        // Must track the pinned AndroidLibXrayLite release in build.yml.
        buildConfigField("String", "XRAY_CORE_VERSION", "\"26.11.9\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true

        if (project.hasProperty("nativeSmoke")) {
            ndk { abiFilters += "x86_64" }
        }
    }

    // The only produced distribution APK contains all four supported ABIs.
    if (standaloneBeta) {
        sourceSets.getByName("release").res.srcDir("src/personal/res")
        sourceSets.getByName("debug").res.srcDir("src/personal/res")
    }
    splits {
        abi { isEnable = false }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            // Signing done separately in CI (apksigner), so release APK is unsigned
            signingConfig = null
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }

    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    kotlinOptions {
        jvmTarget = "21"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/nativeAssets"))
    packaging {
        // Universal download APK: preserve identical ELF bytes; Android extracts
        // compressed JNI libraries during install. Acceptance is gated by
        // native/TV tests and 16 KB ELF checks in CI.
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}


dependencies {
    // Xray core (libv2ray.aar downloaded by CI)
    implementation(files("libs/libv2ray.aar"))
    implementation(files("libs/libbox-minimal.aar").builtBy(prepareLibbox))

    implementation("com.squareup.okhttp3:okhttp:4.12.1")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:4.12.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.browser:browser:1.8.0")
    val composeBom = platform("androidx.compose:compose-bom:2024.11.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.1")
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.work:work-testing:2.12.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
