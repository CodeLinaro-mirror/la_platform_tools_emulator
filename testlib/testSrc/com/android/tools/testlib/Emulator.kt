/*
 * Copyright (C) 2025 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.tools.testlib

import java.io.FileWriter
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.regex.Matcher
import java.util.regex.Pattern
import kotlin.time.Duration
import kotlin.time.TimeSource
import kotlin.time.toDuration
import kotlin.time.toDurationUnit

class Emulator
private constructor(
  private val fileSystem: TestFileSystem,
  private val logFile: LogFile,
  val logCat: LogFile,
  // In accordance with https://cs.android.com/android/platform/superproject/+/master:packages/modules/adb/SERVICES.TXT
  val serialNumber: String,
  private val process: Process,
  val name: String,
  private val isEmuNext: Boolean,
  private val bootMode: BootMode?,
) : AutoCloseable {

  val home: Path
    get() = fileSystem.home

  @JvmOverloads
  @Throws(IOException::class, InterruptedException::class)
  fun waitForBoot(timeout: Long = 12, unit: TimeUnit = TimeUnit.MINUTES) {
    waitForBoot(timeout.toDuration(unit.toDurationUnit()))
  }

  @JvmSynthetic
  @Throws(IOException::class, InterruptedException::class)
  fun waitForBoot(timeout: Duration) {
    TestLogger.log("Emulator#waitForBoot: Waiting for boot completion or snapshot load...")

    val bootCompleteMessage = ".*Boot completed in \\d+ ms.*"
    if (isEmuNext && bootMode == BootMode.FROM_SNAPSHOT_NO_SNAPSHOT_SAVE) {
      // qemu-next emits both "Boot completed in ... ms" and "Snapshot 'default_boot' loaded in ... ms"
      // during snapshot restore; wait for both regardless of their order.
      val emuNextSnapshotLoadMessage = ".*Snapshot 'default_boot' loaded in \\d+ ms.*"
      val start = TimeSource.Monotonic.markNow()
      val matcher =
        logFile.waitForMatchingLine(
          "($bootCompleteMessage)|($emuNextSnapshotLoadMessage)",
          timeout.inWholeMilliseconds,
          TimeUnit.MILLISECONDS,
        )
      val remainingMessage = if (matcher.group(1) != null) emuNextSnapshotLoadMessage else bootCompleteMessage
      val remainingMillis = maxOf(1L, (timeout - start.elapsedNow()).inWholeMilliseconds)
      logFile.waitForMatchingLine(remainingMessage, remainingMillis, TimeUnit.MILLISECONDS)
      TestLogger.log("Emulator#waitForBoot: Snapshot load confirmed.")
      return
    }

    val snapshotLoadMessage = ".*Successfully loaded snapshot 'default_boot'.*"
    val combinedRegex = "($bootCompleteMessage)|($snapshotLoadMessage)"

    val matcher = logFile.waitForMatchingLine(combinedRegex, timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)

    when {
      matcher.group(1) != null -> TestLogger.log("Emulator#waitForBoot: Cold boot confirmed.")
      matcher.group(2) != null -> TestLogger.log("Emulator#waitForBoot: Snapshot load confirmed.")
      else -> TestLogger.log("Emulator#waitForBoot: Unknown boot completion message.")
    }
  }

  @Throws(InterruptedException::class, IOException::class)
  override fun close() {
    process.destroy()
    process.waitFor()
  }

  /** The mode in which the [Emulator] should be started. */
  enum class BootMode {
    /** Cold boot, no snapshot used or saved. */
    COLD_BOOT_NO_SNAPSHOT_SAVE,
    /** Boot from an existing snapshot, no snapshot saved. */
    FROM_SNAPSHOT_NO_SNAPSHOT_SAVE,
    /** Cold boot, then save the state to a snapshot upon shutdown. */
    COLD_BOOT_AND_SNAPSHOT_SAVE,
  }

  /** A particular supported [Emulator] image to use. */
  enum class SystemImage(basePath: String) {
    // Google API, userdebug builds
    API_30("system_image_android-30_default"),
    API_31("system_image_android-31_default"),
    API_33("system_image_android-33_default"),
    API_35("system_image_android-35_default"),
    API_37("system_image_android-37_default"),
    API_37_2("system_image_android-37.2_default"),
    // Android Automated Test Device system image
    API_33_ATD("system_image_android-33_aosp_atd"),
    // Google Play builds
    API_33_PlayStore("system_image_android-33PlayStore_default"),
    API_35_PlayStore("system_image_android-35PlayStore_default");

    /** Path to the image for this emulator [SystemImage]. */
    @JvmField val path: String

    init {
      require(!basePath.contains("x86_64") && !basePath.contains("arm64")) {
        "System image path must be architecture-agnostic (got: $basePath)"
      }
      // When running on M1 Mac, we need to use arm64 images
      val archPath = if (Environment.isArm64()) "${basePath}_arm64" else "${basePath}_x86_64"
      // When running from IDE, we need to adjust the path of the artifact.
      // Run "bazel cquery --output=files @system_image_android-31_default_x86_64//:*"
      // to see the actual path.
      path = if (Environment.runningFromBazel()) archPath else "_main~_repo_rules~$archPath"
    }
  }

  companion object {
    /**
     * By default, we set the emulator to a system image that most integration tests should be using. This version corresponds to
     * `INTEGRATION_TEST_SYSTEM_IMAGE` in Bazel.
     */
    @JvmField val DEFAULT_EMULATOR_SYSTEM_IMAGE: SystemImage = SystemImage.API_31

    @Throws(IOException::class)
    private fun writeMinimalAvdConfig(
      writer: FileWriter,
      abi: String,
      arch: String,
      systemImage: Path,
      avdConfigOverrides: Map<String, String>,
    ) {
      val properties =
        linkedMapOf(
          "PlayStore.enabled" to "false",
          "abi.type" to abi,
          "avd.ini.encoding" to "UTF-8",
          "hw.accelerometer" to "yes",
          "hw.audioInput" to "yes",
          "hw.battery" to "yes",
          "hw.cpu.arch" to arch,
          "hw.dPad" to "no",
          "hw.device.hash2" to "MD5:524882cfa9f421413193056700a29392",
          "hw.device.manufacturer" to "Google",
          "hw.device.name" to "pixel",
          "hw.gps" to "yes",
          "hw.lcd.density" to "480",
          "hw.lcd.height" to "1920",
          "hw.lcd.width" to "1080",
          "hw.mainKeys" to "no",
          "hw.sdCard" to "yes",
          "hw.sensors.orientation" to "yes",
          "hw.sensors.proximity" to "yes",
          "hw.trackBall" to "no",
          "image.sysdir.1" to systemImage.toString(),
        )
      properties.putAll(avdConfigOverrides)
      for ((key, value) in properties) {
        writer.write("$key=$value${System.lineSeparator()}")
      }
    }

    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class)
    fun createEmulator(fileSystem: TestFileSystem, name: String, systemImage: Path, avdConfigOverrides: Map<String, String> = emptyMap()) {
      try {
        if (SnapshotSetup.setupFromSnapshot(fileSystem, name, systemImage)) {
          TestLogger.log("Successfully configured AVD from snapshot.")
          return
        }
      } catch (e: IOException) {
        TestLogger.log("Failed to setup from snapshot, continuing: ${e.message}")
      }
      val avdHome = getAvdHome(fileSystem)
      Files.createDirectories(avdHome)

      val sourceProperties = systemImage.resolve("source.properties")
      val api = getString(sourceProperties, "AndroidVersion.ApiLevel=(.*)")
      val abi = getString(sourceProperties, "SystemImage.Abi=(.*)").group(1)
      val arch = emulatorArchitectureFrom(abi)

      val emuIni = avdHome.resolve("$name.ini")
      Files.deleteIfExists(emuIni)
      Files.createFile(emuIni)
      FileWriter(emuIni.toFile()).use { writer ->
        val ls = System.lineSeparator()
        writer.write("avd.ini.encoding=UTF-8$ls")
        writer.write("path=$avdHome/$name.avd$ls")
        writer.write("path.rel=avd/$name.avd$ls")
        writer.write("target=android-${api.group(1)}$ls")
      }

      val configIni = avdHome.resolve("$name.avd").resolve("config.ini")
      Files.createDirectories(configIni.parent)
      FileWriter(configIni.toFile()).use { writer ->
        writeMinimalAvdConfig(writer, abi, arch, systemImage, avdConfigOverrides)
      }
    }

    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class, InterruptedException::class)
    fun start(
      fileSystem: TestFileSystem,
      sdk: AndroidSdk,
      display: Display,
      name: String,
      grpcPort: Int,
      extraEmulatorFlags: List<String>,
      bootMode: BootMode? = BootMode.COLD_BOOT_NO_SNAPSHOT_SAVE,
    ): Emulator {
      val isEmuNext = "1" == System.getProperty("emulator.test.emulator.is-emu-next")
      val emulatorDir =
        if (isEmuNext) {
          if (Environment.isArm64()) "emulators-arm64/latest" else "emulators/latest"
        } else {
          if (Environment.isArm64()) "emulator-arm64" else "emulator"
        }
      return start(
        fileSystem,
        sdk.sourceDir.resolve(emulatorDir).resolve("emulator"),
        isEmuNext,
        sdk.sourceDir,
        display,
        name,
        grpcPort,
        extraEmulatorFlags,
        bootMode,
      )
    }

    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class, InterruptedException::class)
    fun start(
      fileSystem: TestFileSystem,
      emulatorBinary: Path,
      isEmuNext: Boolean,
      sdkDir: Path,
      display: Display,
      name: String,
      grpcPort: Int,
      extraEmulatorFlags: List<String>,
      bootMode: BootMode? = BootMode.COLD_BOOT_NO_SNAPSHOT_SAVE,
    ): Emulator {
      val logsDir = Files.createTempDirectory(Environment.getTestOutputDir(), "emulator_logs")
      val logCat = LogFile(logsDir.resolve("${name}_logcat.txt"))

      val procArgs =
        mutableListOf(
          emulatorBinary.toString(),
          "@$name",
          // This port value needs to be unique for each emulator
          "-grpc",
          grpcPort.toString(),
          "-delay-adb",
          "-no-boot-anim",
          "-verbose",
          "-show-kernel",
          "-logcat",
          "*:V",
          "-logcat-output",
          logCat.path.toFile().absolutePath,
        )

      when (bootMode) {
        BootMode.COLD_BOOT_NO_SNAPSHOT_SAVE -> procArgs.add("-no-snapshot")
        BootMode.FROM_SNAPSHOT_NO_SNAPSHOT_SAVE -> procArgs.add("-no-snapshot-save")
        BootMode.COLD_BOOT_AND_SNAPSHOT_SAVE -> procArgs.add("-no-snapshot-load")
        null -> {}
      }

      procArgs.addAll(extraEmulatorFlags)
      val pb = ProcessBuilder(procArgs)
      pb.environment()["HOME"] = fileSystem.home.toString()
      pb.environment()["ANDROID_EMULATOR_HOME"] = fileSystem.androidHome.toString()
      pb.environment()["ANDROID_AVD_HOME"] = getAvdHome(fileSystem).toString()
      pb.environment()["ANDROID_SDK_ROOT"] = sdkDir.toAbsolutePath().toString()
      // Older emulators (go/aog/3448633) check if this directory exists:
      Files.createDirectories(sdkDir.toAbsolutePath().resolve("platforms"))
      pb.environment()["ANDROID_PREFS_ROOT"] = fileSystem.home.toString()
      display.display?.let { pb.environment()["DISPLAY"] = it }
      // On older emulators in a remote desktop session, the hardware acceleration won't start
      // properly without this env var.
      pb.environment()["CHROME_REMOTE_DESKTOP_SESSION"] = "1"

      val logFileOut = LogFile(logsDir.resolve("${name}_stdout.txt"))
      val logFileErr = LogFile(logsDir.resolve("${name}_stderr.txt"))
      pb.redirectOutput(logFileOut.path.toFile())
      pb.redirectError(logFileErr.path.toFile())
      val process = pb.start()

      // There's no easy/reliable way to determine whether an emulator even CAN start on this
      // machine, so we check for the process crashing, that way we can report why the test will
      // fail and potentially cut down on confusion while investigating.
      Thread {
        try {
          Thread.sleep(10000)
        } catch (_: InterruptedException) {
          // ignore
        }
        if (!process.isAlive) {
          val exitCode = process.exitValue()
          if (exitCode != 0) {
            System.err.printf(
              "Emulator process (PID=%d) exited unexpectedly with" +
                " code==%d. If you are running on a VM, it's" +
                " possible that nested virtualization is not" +
                " supported. To test this, you can try starting" +
                " the emulator manually. Most likely though, if" +
                " you're seeing this message, it means that the" +
                " emulator won't work on your machine.%n",
              process.pid(),
              exitCode,
            )
          }
        }
      }
        .start()

      val serialNumber =
        if (isEmuNext) {
          logFileOut
            .waitForMatchingLine(
              ".*Expected adb serial number: (emulator-\\d+)",
              2,
              TimeUnit.MINUTES,
            )
            .group(1)
        } else {
          "emulator-" +
            logFileOut
              .waitForMatchingLine(
                ".*control console listening on port (\\d+), ADB on port \\d+",
                2,
                TimeUnit.MINUTES,
              )
              .group(1)
        }
      return Emulator(fileSystem, logFileOut, logCat, serialNumber, process, name, isEmuNext, bootMode)
    }

    private fun emulatorArchitectureFrom(abi: String): String =
      when (abi) {
        "arm64-v8a" -> "arm64"
        "x86_64" -> "x86_64"
        else -> throw IllegalArgumentException("Unknown emulator architecture for the abi $abi")
      }

    private fun getAvdHome(fileSystem: TestFileSystem): Path = fileSystem.androidHome.resolve("avd")

    @Throws(IOException::class)
    private fun getString(file: Path, regex: String): Matcher {
      val fileString = Files.readString(file)
      val matcher = Pattern.compile(regex).matcher(fileString)
      if (!matcher.find()) {
        throw IllegalStateException("Regex '$regex' not found in $file")
      }
      return matcher
    }
  }
}
