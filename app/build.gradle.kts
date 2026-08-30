plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.groundzero.mesh.app"
    compileSdk = 35

    // Matched to :slm, which is where the real NDK requirement is. Left unset, AGP picks its
    // own default version and fails the build if that exact one is not installed.
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "org.groundzero.mesh.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14" // pairs with Kotlin 1.9.24
    }

    sourceSets["main"].java.srcDir("src/main/kotlin")
    sourceSets["test"].java.srcDir("src/test/kotlin")

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"

        // Legacy packaging, on purpose, and the reason is the model.
        //
        // With the modern default (`useLegacyPackaging = false`) native libraries are stored
        // uncompressed *inside* the APK and loaded straight out of it — they are never
        // written to `nativeLibraryDir`. That is excellent for real libraries and useless
        // for the GGUF, which is not loaded by `System.loadLibrary` at all: llama.cpp needs a
        // path it can mmap. Legacy packaging makes the installer extract everything in
        // `jniLibs` to a real directory, which is what turns `libgzm-model.so` into an
        // ordinary file the model loader can open. See ModelStore for the whole argument.
        //
        // The cost is honest and worth stating: the model is then stored twice on the
        // device, once compressed in the APK and once extracted.
        jniLibs.useLegacyPackaging = true

        // The model is not an ELF object and llvm-strip says so, loudly, on every build. It
        // recovers and packages the file unchanged, but the message reads exactly like a
        // broken native library, which is the wrong thing to leave in a build log.
        jniLibs.keepDebugSymbols += "**/libgzm-model.so"
    }
}

// Runs the real L3 GatewayServer headless on the laptop (see GwHeadless.kt). Two uses:
//   ./gradlew :app:runHeadlessGateway -PgwArgs="--sim"          emulation: a simulated mesh
//   ./gradlew :app:runHeadlessGateway -PgwArgs="localhost 7802" relay bridge onto :core:runRelay
tasks.register<JavaExec>("runHeadlessGateway") {
    group = "application"
    description = "Serve the responder dashboard headless (args via -PgwArgs, default '--sim')"
    dependsOn("compileDebugKotlin", ":core:jar")
    workingDir = rootProject.projectDir
    mainClass.set("org.groundzero.mesh.app.gateway.GwHeadlessKt")
    val runtimeJars = configurations.getByName("debugRuntimeClasspath")
        .filter { it.name.endsWith(".jar") && (it.name.contains("nanohttpd") || it.name.contains("kotlin-stdlib") || it.name.contains("annotations")) }
    classpath = files(
        layout.buildDirectory.dir("tmp/kotlin-classes/debug"),
        project(":core").tasks.getByName("jar").outputs.files,
        runtimeJars,
    )
    args = (project.findProperty("gwArgs") as String?)?.split(" ") ?: listOf("--sim")
}

dependencies {
    implementation(project(":core"))

    // The on-device model. Split into its own module so that the NDK/CMake build of
    // llama.cpp — the slowest and most fragile part of this project's build — is not in the
    // path of every app compile, and so `core` stays a plain JDK library with no Android
    // dependency of any kind.
    implementation(project(":slm"))

    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.2")
    implementation("androidx.lifecycle:lifecycle-service:2.8.2")
    implementation("androidx.core:core-ktx:1.13.1")

    // Offline peer discovery + auto-upgraded data channel.
    implementation("com.google.android.gms:play-services-nearby:19.3.0")

    // L3 responder gateway: tiny embedded HTTP server on the gateway phone.
    implementation("org.nanohttpd:nanohttpd:2.3.1")

    // Camera. `camera-video` is the recorder; `camera-view` is deliberately absent — the
    // victim screen shows no viewfinder, because a person deciding whether to press SOS
    // should not be composing a shot.
    val cameraX = "1.3.4"
    implementation("androidx.camera:camera-core:$cameraX")
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-video:$cameraX")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}
