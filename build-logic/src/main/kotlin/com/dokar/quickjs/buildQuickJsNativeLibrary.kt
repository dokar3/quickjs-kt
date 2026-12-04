package com.dokar.quickjs

import org.gradle.api.Project
import org.gradle.kotlin.dsl.support.serviceOf
import org.gradle.process.ExecOperations
import java.io.File
import java.util.Properties

/**
 * Configures and builds the native QuickJS library for [platform] with CMake - shared or static,
 * with or without the JNI bridge, in [release] (MinSizeRel) or debug (Debug) - and, when [outputDir]
 * is given, copies the built library there.
 */
internal fun Project.buildQuickJsNativeLibrary(
    cmakeFile: File,
    platform: Platform,
    sharedLib: Boolean,
    withJni: Boolean,
    release: Boolean,
    outputDir: File? = null,
    withPlatformSuffixIfCopy: Boolean = false,
) {
    if (withJni) {
        val home = when (platform) {
            Platform.windows_x64 -> windowX64JavaHome()
            Platform.linux_x64 -> linuxX64JavaHome()
            Platform.linux_aarch64 -> linuxAarch64JavaHome()
            Platform.macos_x64 -> macosX64JavaHome()
            Platform.macos_aarch64 -> macosAarch64JavaHome()
            else -> error("Unsupported platform: '$platform'")
        }
        if (home == null) {
            println("Skip building JNI library for '$platform' because JDK is not found.")
            return
        }
    }

    val libType = if (sharedLib) "shared" else "static"
    println("Building $libType native library for target '$platform'...")

    // Ensure scripts in native/cmake are executable
    val cmakeScriptsDir = File(cmakeFile.parentFile, "cmake")
    if (cmakeScriptsDir.exists()) {
        cmakeScriptsDir.listFiles { _, name -> name.endsWith(".sh") }?.forEach {
            if (it.exists() && !it.canExecute()) {
                println("Setting execute permission for ${it.name}")
                it.setExecutable(true)
            }
        }
    }

    val buildType = if (release) "MinSizeRel" else "Debug"
    val commonArgs = arrayOf(
        "-B",
        "build/$platform",
        "-DCMAKE_BUILD_TYPE=${buildType}",
        "-DTARGET_PLATFORM=$platform",
        "-DBUILD_WITH_JNI=${if (withJni) "ON" else "OFF"}",
        "-DLIBRARY_TYPE=${if (sharedLib) "shared" else "static"}",
    )

    // Generators
    val ninja = "-G Ninja"
    val xcode = "-G Xcode"

    fun javaHomeArg(home: String): String {
        return "-DPLATFORM_JAVA_HOME=$home"
    }

    val generateArgs = if (withJni) {
        when (platform) {
            Platform.windows_x64 -> commonArgs + ninja + javaHomeArg(windowX64JavaHome()!!)
            Platform.linux_x64 -> commonArgs + ninja + javaHomeArg(linuxX64JavaHome()!!)
            Platform.linux_aarch64 -> commonArgs + ninja + javaHomeArg(linuxAarch64JavaHome()!!)
            Platform.macos_x64 -> commonArgs + ninja + javaHomeArg(macosX64JavaHome()!!)
            Platform.macos_aarch64 -> commonArgs + ninja + javaHomeArg(macosAarch64JavaHome()!!)
            else -> error("Unsupported platform: '$platform'")
        }
    } else {
        when (platform) {
            Platform.windows_x64,
            Platform.linux_aarch64,
            Platform.linux_x64,
            Platform.macos_aarch64,
            Platform.macos_x64 -> commonArgs + ninja

            Platform.ios_aarch64,
            Platform.ios_x64,
            Platform.ios_simulator_aarch64,
            Platform.tvos_aarch64,
            Platform.tvos_simulator_aarch64 -> commonArgs + xcode
        }
    }

    // The Xcode generator is multi-config and ignores CMAKE_BUILD_TYPE when choosing
    // what to build, so pass the config to cmake (before '--') or it silently builds Debug.
    val buildArgs = when (platform) {
        Platform.ios_aarch64 -> arrayOf(
            commonArgs[1],
            "--config",
            buildType,
            "--",
            "-sdk",
            "iphoneos"
        )

        Platform.ios_x64,
        Platform.ios_simulator_aarch64 -> arrayOf(
            commonArgs[1],
            "--config",
            buildType,
            "--",
            "-sdk",
            "iphonesimulator"
        )

        Platform.tvos_aarch64 -> arrayOf(
            commonArgs[1],
            "--config",
            buildType,
            "--",
            "-sdk",
            "appletvos"
        )

        Platform.tvos_simulator_aarch64 -> arrayOf(
            commonArgs[1],
            "--config",
            buildType,
            "--",
            "-sdk",
            "appletvsimulator"
        )

        else -> arrayOf(commonArgs[1])
    }

    fun findCmakeExecutable(): String {
        val fromProp = envVarOrLocalPropOf("CMAKE_PATH")
        if (fromProp != null) return fromProp

        // Try 'cmake' in PATH first
        try {
            val result = project.providers.exec {
                commandLine("which", "cmake")
            }.standardOutput.asText.get().trim()
            if (result.isNotEmpty() && File(result).exists()) {
                return result
            }
        } catch (ignored: Throwable) {
        }

        // Try common locations on macOS/Linux if not in PATH
        val commonPaths = listOf(
            "/usr/local/bin/cmake",
            "/opt/homebrew/bin/cmake",
            "/usr/bin/cmake",
            "/bin/cmake"
        )
        for (path in commonPaths) {
            if (File(path).exists()) {
                return path
            }
        }
        return "cmake"
    }

    val cmakeExecutable = findCmakeExecutable()

    fun runCommand(vararg args: Any) {
        val cmd = args[0].toString()
        val actualArgs = if (cmd == "cmake") {
            val list = args.toMutableList()
            list[0] = cmakeExecutable
            list.toTypedArray()
        } else {
            args
        }
        try {
            val execOps = project.serviceOf<ExecOperations>()
            execOps.exec {
                workingDir(cmakeFile.parentFile)
                this.standardOutput = System.out
                this.errorOutput = System.err
                commandLine(*actualArgs)
            }
        } catch (e: Throwable) {
            val isCmake = args.isNotEmpty() && args[0].toString() == "cmake"
            if (isCmake) {
                val errorText = e.toString() + " " + (e.cause?.toString() ?: "")
                if (errorText.contains("No such file", ignoreCase = true) ||
                    errorText.contains("error=2") ||
                    errorText.contains("not found", ignoreCase = true) ||
                    errorText.contains("Could not start", ignoreCase = true)
                ) {
                    val pathEnv = System.getenv("PATH")
                    throw IllegalStateException(
                        "CMake is not found. Tried: '$cmakeExecutable'. " +
                                "Please install CMake or set 'CMAKE_PATH' in local.properties. " +
                                "Current PATH: $pathEnv",
                        e
                    )
                }
            }
            throw e
        }
    }

    fun copyLibToOutputDir(outDir: File) {
        // Copy built library to output dir
        if (!outDir.exists() && !outDir.mkdirs()) {
            error("Failed to create library output dir: $outDir")
        }
        println("Copying built QuickJS $libType library to ${file(outDir)}")
        val (dir, ext) = if (sharedLib) {
            when (platform.osName) {
                "windows" -> "" to "dll"
                "linux" -> "" to "so"
                "macos" -> "" to "dylib"
                else -> error("Unsupported platform: $platform")
            }
        } else {
            when (platform) {
                Platform.ios_aarch64 -> "$buildType-iphoneos/" to "a"

                Platform.ios_x64 -> "$buildType-iphonesimulator/" to "a"

                Platform.ios_simulator_aarch64 -> "$buildType-iphonesimulator/" to "a"

                Platform.tvos_aarch64 -> "$buildType-appletvos/" to "a"

                Platform.tvos_simulator_aarch64 -> "$buildType-appletvsimulator/" to "a"

                else -> "" to "a"
            }
        }
        val prefix = if (sharedLib && platform.osName == "windows") "" else "lib"
        val libraryFile = file("native/build/$platform/${dir}${prefix}quickjs.$ext")
        val destFilename = if (withPlatformSuffixIfCopy) {
            "${prefix}quickjs_${platform}.$ext"
        } else {
            "${prefix}quickjs.$ext"
        }
        libraryFile.copyTo(File(outDir, destFilename), overwrite = true)
    }

    // Generate build files
    runCommand("cmake", *generateArgs, "./")
    // Build
    runCommand("cmake", "--build", *buildArgs)

    if (outputDir != null) {
        copyLibToOutputDir(outputDir)
    }
}

/// Multiplatform JDK locations

private fun Project.windowX64JavaHome() =
    envVarOrLocalPropOf("JAVA_HOME_WINDOWS_X64")
        ?: currentJavaHomeIfMatching(Platform.windows_x64)

private fun Project.linuxX64JavaHome() =
    envVarOrLocalPropOf("JAVA_HOME_LINUX_X64")
        ?: currentJavaHomeIfMatching(Platform.linux_x64)

private fun Project.linuxAarch64JavaHome() =
    envVarOrLocalPropOf("JAVA_HOME_LINUX_AARCH64")
        ?: currentJavaHomeIfMatching(Platform.linux_aarch64)

private fun Project.macosX64JavaHome() =
    envVarOrLocalPropOf("JAVA_HOME_MACOS_X64")
        ?: currentJavaHomeIfMatching(Platform.macos_x64)

private fun Project.macosAarch64JavaHome() =
    envVarOrLocalPropOf("JAVA_HOME_MACOS_AARCH64")
        ?: currentJavaHomeIfMatching(Platform.macos_aarch64)

private fun Project.currentJavaHomeIfMatching(platform: Platform): String? {
    if (currentPlatform != platform) return null
    return envVarOrLocalPropOf("JAVA_HOME") ?: System.getProperty("java.home")
}

private fun Project.envVarOrLocalPropOf(key: String): String? {
    val localProperties = Properties()
    val localPropertiesFile = project.rootDir.resolve("local.properties")
    if (localPropertiesFile.exists()) {
        localPropertiesFile.inputStream().use {
            localProperties.load(it)
        }
    }
    return System.getenv(key) ?: localProperties[key]?.toString()
}
