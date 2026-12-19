plugins {
    id("com.android.application")
    id("com.chaquo.python")
}

android {
    namespace = "io.github.yamichi77.musedroid"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.github.yamichi77.musedroid"
        minSdk = 29
        targetSdk = 35
        versionCode = 10
        versionName = "1.0.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    defaultConfig.manifestPlaceholders["serviceIcon"] = "@drawable/mark"
    defaultConfig.manifestPlaceholders["accessIcon"] = "@drawable/mark"
    if (providers.gradleProperty("personalAvatar").orNull == "true") {
        buildTypes.getByName("release").manifestPlaceholders["serviceIcon"] = "@drawable/access_avatar"
        buildTypes.getByName("release").manifestPlaceholders["accessIcon"] = "@drawable/portrait_avatar"
        val icons = rootProject.file(".work/face/res")
        require(icons.resolve("drawable/access_avatar.png").isFile)
        sourceSets.getByName("release").res.directories.addAll(listOf(icons.absolutePath, "src/personal/res"))
    }
    sourceSets.getByName("androidTest").assets.directories.add("../vendor/muse-gadget-sdk/linux/tests/vectors")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Non-debuggable local install. This personal build uses this PC's local key.
    buildTypes.getByName("release") { signingConfig = signingConfigs.getByName("debug") }
}
chaquopy {
    defaultConfig {
        version = "3.13"
        providers.environmentVariable("MUSE_BUILD_PYTHON").orNull?.let { buildPython(it) }
        pip {
            install("cryptography==42.0.8")
            install("websockets==17.2")
        }
    }
    sourceSets.getByName("main") {
        srcDirs("src/main/python", "../vendor/muse-gadget-sdk/linux/src")
    }
}
dependencies {
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
