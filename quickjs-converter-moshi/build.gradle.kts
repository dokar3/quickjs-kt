plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.mavenPublish)
    alias(libs.plugins.ksp)
    id("com.dokar.quickjs.disable-unsupported-platform-tasks")
}

kotlin {
    androidTarget {
        publishLibraryVariants("release")
    }
    jvm()

    applyDefaultHierarchyTemplate()

    jvmToolchain {
        languageVersion.set(JavaLanguageVersion.of(11))
    }

    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation(project(":quickjs"))
                implementation(libs.moshi)
            }
        }

        jvmTest.dependencies {
            implementation(libs.kotlin.test.junit)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

android {
    namespace = "com.dokar.quickjs.converter.moshi"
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

dependencies {
    add("kspJvmTest", libs.moshi.kotlin.codegen)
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
