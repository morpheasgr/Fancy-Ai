plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.mrj.fancyai.image"
    compileSdk = 37
    ndkVersion = "30.0.16248370"

    defaultConfig {
        minSdk = 33
        ndk {
            abiFilters.add("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DCMAKE_BUILD_TYPE=Release",
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "4.1.2"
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

tasks.named<Delete>("clean") {
    delete(layout.projectDirectory.dir(".cxx"))
}

// The DiT engine (FLUX.2 / Z-Image / Qwen Image) needs the stable-diffusion.cpp checkout
// from tools/dit_engine/fetch-source.sh plus a Hexagon SDK. Without that checkout the task
// is skipped so the rest of the app still builds; DiT models then fail to load at runtime.
// Pass -Pfancy.skipDitEngine=true to skip it even when the checkout is present.
val ditEngineSource = rootProject.file("tools/dit_engine/src/stable-diffusion.cpp")
val ditEngineAvailable = ditEngineSource.resolve("CMakeLists.txt").exists() &&
    !providers.gradleProperty("fancy.skipDitEngine").map(String::toBoolean).getOrElse(false)
if (!ditEngineAvailable) {
    logger.warn(
        "buildDitEngine skipped: run tools/dit_engine/fetch-source.sh to include the DiT " +
            "engine (FLUX.2 / Z-Image / Qwen Image). Other features are unaffected."
    )
}

val buildDitEngine = tasks.register<Exec>("buildDitEngine") {
    description = "Compiles libdit_engine.so and Hexagon DSP skels using tools/dit_engine/build.sh"
    workingDir = rootProject.file("tools/dit_engine")
    commandLine("./build.sh")
    enabled = ditEngineAvailable

    if (ditEngineAvailable) inputs.dir(ditEngineSource.resolve("src"))
    inputs.file(rootProject.file("tools/dit_engine/DitEngine.cpp"))
    inputs.file(rootProject.file("image/src/main/cpp/sd/DitEngine.h"))
    inputs.file(rootProject.file("tools/dit_engine/build.sh"))
    outputs.file(rootProject.file("image/src/main/jniLibs/arm64-v8a/libdit_engine.so"))
}

tasks.named("preBuild") {
    dependsOn(buildDitEngine)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.coroutines)
}
