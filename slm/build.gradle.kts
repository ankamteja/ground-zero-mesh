plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.groundzero.mesh.slm"
    compileSdk = 35

    // Pinned, and not left to AGP's default.
    //
    // AGP picks an NDK by version string and fails the whole build — including tasks in
    // other modules — if that exact one is absent. r27 is also the floor for building
    // llama.cpp cleanly: earlier toolchains are missing the arm64 fp16 intrinsics its
    // quantised kernels use.
    ndkVersion = "27.0.12077973"

    defaultConfig {
        minSdk = 24

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DCMAKE_BUILD_TYPE=Release",
                )
                cppFlags += "-std=c++17"
            }
        }

        // arm64 only, deliberately.
        //
        // Every Android phone sold since 2019 is arm64, and the other ABIs would each add
        // their own copy of llama.cpp to an APK that already carries a model. armeabi-v7a in
        // particular has no usable dot-product path, so a 32-bit build would produce an
        // advisory nobody would wait for while making the download larger for everyone.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets["main"].java.srcDir("src/main/kotlin")
    sourceSets["test"].java.srcDir("src/test/kotlin")
}

dependencies {
    implementation(project(":core"))
    testImplementation("junit:junit:4.13.2")
}
