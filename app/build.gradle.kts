plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.savescum.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.savescum.android"
        minSdk = 26
        targetSdk = 35
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    // One fixed key, so each new APK installs over the last. It only protects against
    // mixing builds up: anyone who can read this project can sign with it.
    signingConfigs {
        getByName("debug") {
            storeFile = file("sideload.jks")
            storePassword = "savescum"
            keyAlias = "savescum"
            keyPassword = "savescum"
        }
    }
    buildFeatures { compose = true }
    sourceSets { getByName("androidTest").resources.srcDir("src/test/resources") }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources.excludes += setOf(
            "META-INF/versions/**", "META-INF/*.kotlin_module", "META-INF/DEPENDENCIES", "META-INF/INDEX.LIST",
            "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/io.netty.versions.properties",
        )
    }
    lint { abortOnError = false; checkReleaseBuilds = false }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    // Steam sign-in and cloud files, with the versions JavaSteam 1.8.0 asks for
    implementation("in.dragonbra:javasteam:1.8.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.83")
    implementation("com.google.protobuf:protobuf-java:4.31.1")
    implementation("org.tukaani:xz:1.11")
    implementation("com.github.luben:zstd-jni:1.5.7-6@aar")
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    implementation(platform("androidx.compose:compose-bom:2025.06.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.1")
    implementation("com.google.zxing:core:3.5.3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
}
