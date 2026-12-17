plugins {
    alias(libs.plugins.android.library)
}

// Built only when tools/llama_tts/fetch-source.sh has fetched llama.cpp; otherwise the
// llama.cpp speech models are simply unavailable (LlamaSpeech.available is false).
val llamaTtsAvailable = rootProject.file("tools/llama_tts/src/llama.cpp/CMakeLists.txt").isFile
if (!llamaTtsAvailable) logger.lifecycle("llama.cpp speech engine skipped: run tools/llama_tts/fetch-source.sh to include it.")

android {
    namespace = "com.mrj.fancyai.voice"
    compileSdk = 37
    ndkVersion = "30.0.16248370"

    defaultConfig {
        minSdk = 33
        ndk {
            abiFilters.add("arm64-v8a")
        }
        if (llamaTtsAvailable) {
            externalNativeBuild {
                cmake {
                    arguments += listOf(
                        "-DANDROID_PLATFORM=android-33",
                        "-DCMAKE_BUILD_TYPE=Release",
                        "-DANDROID_STL=c++_static",
                    )
                    cppFlags += listOf("-O3")
                }
            }
        }
    }

    if (llamaTtsAvailable) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "4.1.2"
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        aidl = true
    }

    lint {
        lintConfig = rootProject.file("app/lint.xml")
        checkAllWarnings = true
        warningsAsErrors = true
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.annotation)
    implementation(libs.coroutines)
}
