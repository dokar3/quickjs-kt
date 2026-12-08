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

        // The lowest compileSdk an app may use. Without this the Android Gradle plugin
        // writes the library's own compileSdk and checkAarMetadata rejects older apps.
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
