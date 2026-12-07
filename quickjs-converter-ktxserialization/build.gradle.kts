plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.mavenPublish)
    alias(libs.plugins.serialization)
    id("com.dokar.quickjs.disable-unsupported-platform-tasks")
}

kotlin {
    androidTarget {
        publishLibraryVariants("release")
    }
    jvm()

    mingwX64()
    linuxX64()
    linuxArm64()
    macosX64()
    macosArm64()
    iosX64()
    iosArm64()
    iosSimulatorArm64()

    applyDefaultHierarchyTemplate()

    jvmToolchain {
        languageVersion.set(JavaLanguageVersion.of(11))
    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation(project(":quickjs"))
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.serialization.properties)
            }
        }

        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }

        val jvmTest by getting {
            // dependsOn is now automatic with hierarchy template
        }
    }
}

android {
    namespace = "com.dokar.quickjs.converter.ktxserialization"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()

        // An app has to compile against at least this API level to use the library. Without
        // this block the Android Gradle plugin writes our own compileSdk here, and an app
        // that compiles against anything older fails at checkAarMetadata although the
        // library uses no API newer than its minSdk.
        aarMetadata {
            minCompileSdk = libs.versions.android.minSdk.get().toInt()
        }
        multiDexEnabled = true

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }
}

afterEvaluate {
    // Disable Android tests
    tasks.matching { it.name == "testDebugUnitTest" }.configureEach {
        enabled = false
    }
    tasks.matching { it.name == "testReleaseUnitTest" }.configureEach {
        enabled = false
    }
}
