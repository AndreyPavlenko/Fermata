import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.PathSensitivity
import org.gradle.nativeplatform.platform.internal.DefaultNativePlatform
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJLinkTask
import org.jetbrains.compose.desktop.application.tasks.AbstractProguardTask

plugins {
	alias(libs.plugins.kotlinJvm)
	alias(libs.plugins.composeMultiplatform)
	alias(libs.plugins.composeCompiler)
}

dependencies {
	implementation(projects.shared)
	implementation(libs.compose.ui)
	implementation(libs.compose.foundation)
	implementation(libs.compose.material3)
	implementation(libs.okio)
	implementation(libs.kotlinx.serialization.json)
	implementation(libs.kotlinx.coroutinesSwing)
	implementation(libs.compose.components.resources)
	testImplementation(libs.kotlin.test)
	testImplementation(libs.kotlin.testJunit)
}

val resourcesDir = layout.buildDirectory.dir("resources")
val desktopIcon = project(":shared").file("src/commonMain/composeResources/drawable/ic_launcher.png")
val jniBuildDir =
	layout.buildDirectory
		.dir("jni")
		.get()
		.asFile
val os = DefaultNativePlatform.getCurrentOperatingSystem()
val arch = DefaultNativePlatform.getCurrentArchitecture()
val platform = if (os.isWindows) "windows-x64" else "linux-x64"
val nativeSupported = (os.isLinux || os.isWindows) && !arch.isArm
val gstTask = if (os.isWindows) ":depends:gstWindowsX64" else ":depends:gstLinuxX64"
val nativeDir = resourcesDir.get().dir(platform).asFile

fun checkNative() = check(nativeSupported) { "Native build is unavailable on $os $arch" }

@Suppress("UNCHECKED_CAST")
val modules = rootProject.extra["modules"] as Map<String, Boolean>
val onnxruntime = modules.getValue("piper") || modules.getValue("parakeet")
// Gradle toolchains can't select an exact build, and JCEF comes from this one.
val desktopJavaHome = rootProject.file("depends/install/jbr").path

abstract class DesktopSession :
	BuildService<BuildServiceParameters.None>,
	AutoCloseable {
	private val root = Files.createTempDirectory(Path.of("/tmp"), "fermata-e2e-").toFile()
	private var process: Process? = null
	lateinit var reports: File
		private set

	fun start(script: File, nativeDir: File, reportDir: File): Map<String, String> {
		reports = reportDir.resolve(root.name)
		check(reports.mkdirs()) { "Can't create $reports" }
		Files.createSymbolicLink(root.resolve("libgio-2.0.so").toPath(), nativeDir.resolve("libgio-2.0.so.0").toPath())
		val log = root.resolve("session.log")
		val session =
			ProcessBuilder("bash", script.path)
				.directory(root)
				.redirectErrorStream(true)
				.redirectOutput(log)
				.apply { environment().keys.retainAll(setOf("PATH")) }
				.start()
		process = session
		val ready = root.resolve("ready")
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
		while (!ready.exists()) {
			check(!session.waitFor(50, TimeUnit.MILLISECONDS) && System.nanoTime() < deadline) {
				"Failed to start isolated desktop:\n${log.readText()}"
			}
		}
		val env = ready.readLines().associate { it.substringBefore('=') to it.substringAfter('=') }
		val home = root.resolve("app")
		val display = env.getValue("DISPLAY")
		check(display.matches(Regex(":[0-9]+")) && display != System.getenv("DISPLAY")?.substringBefore('.')) {
			"Invalid private display: $display"
		}
		// KWin may leave XAUTHORITY empty. The X lock must belong to our compositor or Xwayland.
		val owner = File("/tmp/.X${display.drop(1)}-lock").readText().trim().toLong()
		check(
			env["WAYLAND_DISPLAY"] == root.name &&
				session.descendants().anyMatch { it.pid() == owner } && env["HOME"] == home.path &&
				listOf("config", "cache", "data", "state").all { env["XDG_${it.uppercase()}_HOME"] == home.resolve(it).path } &&
				!env["DBUS_SESSION_BUS_ADDRESS"].isNullOrBlank() &&
				env["XDG_RUNTIME_DIR"] == root.path && env["PULSE_SERVER"] == "unix:$root/pulse/native"
		) { "Invalid private desktop environment: $display, $owner, $root" }
		return env + ("LD_LIBRARY_PATH" to root.path)
	}

	private fun stop(session: Process) {
		runCatching {
			session.outputStream.close()
			session.waitFor(10, TimeUnit.SECONDS)
		}
		// D-Bus activation can reparent processes, but they retain the setsid session ID.
		val sid = session.pid().toString()
		repeat(100) { attempt ->
			val ps = ProcessBuilder("ps", "--sid", sid, "-o", "pid=,state=").start()
			val live = ps.inputReader().readLines().filterNot { it.endsWith('Z') }
			check(ps.waitFor() in 0..1) { "Failed to inspect desktop session $sid" }
			if (live.isEmpty() && !session.isAlive) return
			live.forEach {
				ProcessHandle.of(it.trim().substringBefore(' ').toLong()).ifPresent { p ->
					if (attempt < 20) p.destroy() else p.destroyForcibly()
				}
			}
			Thread.sleep(50)
		}
		error("Failed to stop desktop session $sid")
	}

	private fun mounted() = File("/proc/self/mountinfo").useLines { lines ->
		lines.any { File(it.split(' ', limit = 6)[4]).startsWith(root) }
	}

	@OptIn(ExperimentalPathApi::class)
	override fun close() {
		// Gradle may interrupt the closing thread on cancellation. join() waits uninterruptibly.
		CompletableFuture.runAsync {
			try {
				process?.let(::stop)
			} finally {
				// Portals may take a moment to unmount after the private bus closes.
				val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
				while (mounted()) {
					check(System.nanoTime() < deadline) { "Still mounted under $root" }
					Thread.sleep(50)
				}
				root.toPath().deleteRecursively()
				val crashes = reports.listFiles { f -> f.name.startsWith("hs_err_pid") }.orEmpty()
				check(crashes.isEmpty()) { "Desktop JVM crashed: ${crashes.joinToString()}" }
			}
		}.join()
	}
}

kotlin.compilerOptions.freeCompilerArgs.add("-Xadd-modules=jcef")
tasks.withType<org.jetbrains.kotlin.gradle.tasks.UsesKotlinJavaToolchain>().configureEach {
	kotlinJavaToolchain.jdk.use(desktopJavaHome, JavaVersion.VERSION_21)
}

compose.desktop {
	application {
		val pkg = rootProject.group.toString()
		mainClass = "$pkg.MainKt"

		buildTypes.release.proguard {
			configurationFiles.from(project(":shared").file("rules.pro"), project.file("rules.pro"))
		}

		nativeDistributions {
			targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
			packageName = rootProject.name
			packageVersion = libs.versions.appVersionName.get()
			modules("jcef")
			appResourcesRootDir.set(resourcesDir)
			linux {
				menuGroup = "Video"
				appCategory = "Video"
				iconFile.set(desktopIcon)
			}
			windows {
				upgradeUuid = "ac508b16-207b-43d2-bef9-77941ce93bef"
				menu = true
				menuGroup = rootProject.name
				shortcut = true
				iconFile.set(file("icons/fermata.ico"))
			}
		}

		javaHome = desktopJavaHome

		jvmArgs +=
			listOf(
				"-Djava.library.path=\$APPDIR/resources",
				"--enable-native-access=ALL-UNNAMED"
			)
	}
}

val gstPrefix = rootProject.file("depends/install/${rootProject.extra["flavor"]}/$platform")

// cmake --build reconfigures by itself on CMakeLists changes and is a fast no-op when up to date.
val jniBuild =
	tasks.register<Exec>("jniBuild") {
		// The library needs the listed plugins next to it (jvmJniTest loads it from there too).
		dependsOn(gstTask, ":depends:jbr", "bundleGstreamer")
		if (onnxruntime) dependsOn(":depends:onnxruntime")
		if (modules.getValue("piper")) dependsOn(":depends:espeakData")
		environment("JAVA_HOME", desktopJavaHome)
		environment("PKG_CONFIG_PATH", gstPrefix.resolve("lib/pkgconfig").path)
		val buildType = if (providers.gradleProperty("release").isPresent) "Release" else "Debug"
		val switches = modules.map { (name, on) -> "FERMATA_${name.uppercase()}" to if (on) "ON" else "OFF" }
		val configure =
			listOf(
				"cmake",
				"-B",
				jniBuildDir.path,
				"-S",
				file("src/main/cpp").path,
				"-DSRC_DIR=${project(":shared").file("src/jniMain/cpp").invariantSeparatorsPath}",
				"-DDST_DIR=${nativeDir.path}",
				"-DCMAKE_BUILD_TYPE=$buildType"
			) +
				switches.map { (name, value) -> "-D$name=$value" } +
				if (os.isWindows) {
					listOf(
						// The default Visual Studio generator is multi-config and ignores CMAKE_BUILD_TYPE.
						"-G",
						"Ninja",
						"-DCMAKE_MAKE_PROGRAM=${rootProject.file("depends/work/venv/Scripts/ninja.exe").path}"
					)
				} else {
					emptyList()
				}
		// The install target never removes what an earlier build installed.
		val stale =
			listOfNotNull(
				(if (os.isWindows) "onnxruntime.dll" else "libonnxruntime.so.1").takeUnless { onnxruntime },
				(if (os.isWindows) "fermata-vulkan.dll" else "libfermata-vulkan.so").takeUnless { modules.getValue("vulkan") }
			).map(nativeDir::resolve)
		doFirst {
			checkNative()
			stale.forEach { Files.deleteIfExists(it.toPath()) }
			val cache = jniBuildDir.resolve("CMakeCache.txt")
			val settings = if (cache.isFile) cache.readLines() else emptyList()
			if ("CMAKE_BUILD_TYPE:STRING=$buildType" !in settings ||
				switches.any { (name, value) -> "$name:BOOL=$value" !in settings }
			) {
				val p =
					ProcessBuilder(configure)
						.redirectErrorStream(true)
						.apply {
							environment().putAll(environment.mapValues { it.value.toString() })
						}.start()
				p.inputStream.bufferedReader().forEachLine { logger.lifecycle(it) }
				check(p.waitFor() == 0) { "CMake configure failed" }
			}
		}
		commandLine(
			"cmake",
			"--build",
			jniBuildDir.path,
			"--parallel",
			Runtime.getRuntime().availableProcessors().toString(),
			"--target",
			"install"
		)
	}

val adblockBuild =
	tasks.register<Exec>("adblockBuild") {
		mustRunAfter("bundleGstreamer")
		val out =
			layout.buildDirectory
				.dir("cargo")
				.get()
				.asFile
		workingDir(project(":shared").file("src/jniMain/rust/adblock"))
		environment("CARGO_TARGET_DIR", out.path)
		val triple = if (os.isWindows) "x86_64-pc-windows-msvc" else "x86_64-unknown-linux-gnu"
		val library = System.mapLibraryName("fermata_adblock")
		commandLine("cargo", "build", "--release", "--locked", "--target", triple)
		doLast {
			checkNative()
			out.resolve("$triple/release/$library").copyTo(nativeDir.resolve(library), overwrite = true)
		}
	}

// Copies the self-contained GStreamer runtime next to the JNI library: prefix libraries, listed plugins
// and GIO modules. On Linux under their sonames, with $ORIGIN-relative rpaths. No plugin scanner:
// DesktopJni disables registry forking.
val bundleGstreamer =
	tasks.register("bundleGstreamer") {
		dependsOn(gstTask)
		val pluginList = rootProject.file("depends/gst-plugins.txt")
		val sqliteJar = configurations.runtimeClasspath.get().filter { it.name.startsWith("sqlite-bundled-jvm") }
		val stamp = layout.buildDirectory.file("gstreamer-bundle.stamp")
		inputs.files(sqliteJar)
		inputs.file(gstPrefix.resolve(".fermata-stamp"))
		inputs.file(pluginList)
		outputs.file(stamp)
		outputs.upToDateWhen { nativeDir.resolve("gstreamer-1.0").isDirectory }
		doLast {
			checkNative()
			val lib = gstPrefix.resolve("lib")
			val plugins =
				pluginList
					.readLines()
					.map { it.substringBefore('#').trim().split(Regex("\\s+")) }
					.filter {
						it[0].isNotEmpty() &&
							it.getOrElse(2) { "all" } in setOf("all", "desktop", if (os.isWindows) "windows" else "linux")
					}.map { fields -> fields.getOrElse(3) { fields[0] } }
			// jniBuild installs these.
			val jniLibs =
				if (os.isWindows) {
					Regex(
						"(Fermata|whisper|ggml|fermata[-_]|onnxruntime).*\\.dll"
					)
				} else {
					Regex("lib(Fermata|whisper|ggml|fermata[-_]|onnxruntime).*\\.so[.0-9]*")
				}
			nativeDir.listFiles { f -> !jniLibs.matches(f.name) }?.forEach { it.deleteRecursively() }
			if (os.isWindows) {
				gstPrefix
					.resolve("bin")
					.listFiles { f ->
						f.extension == "dll"
					}!!
					.forEach { it.copyTo(nativeDir.resolve(it.name), overwrite = true) }
				plugins.forEach {
					lib.resolve("gstreamer-1.0/gst$it.dll").copyTo(nativeDir.resolve("gstreamer-1.0/gst$it.dll"), overwrite = true)
				}
				lib
					.resolve("gio/modules")
					.listFiles { f ->
						f.extension == "dll"
					}!!
					.forEach { it.copyTo(nativeDir.resolve("gio-modules/${it.name}"), overwrite = true) }
			} else {
				fun run(vararg cmd: String) = ProcessBuilder(*cmd).start().run {
					val out = inputStream.bufferedReader().readText().trim()
					check(waitFor() == 0) { "Failed: ${cmd.joinToString(" ")}" }
					out
				}
				// libsqlite3 is not NEEDED by any bundled library; shipping it lets its sqlite3_* symbols interpose the
				// SQLite embedded in androidx sqliteJni, crashing on a foreign sqlite3* handle.
				val copies =
					lib
						.listFiles { f ->
							".so" in f.name && !f.name.startsWith("libsqlite3") && !Files.isSymbolicLink(f.toPath())
						}!!
						.map {
							it to nativeDir.resolve(run("patchelf", "--print-soname", it.path)) to "\$ORIGIN"
						} +
						plugins.map {
							lib.resolve("gstreamer-1.0/libgst$it.so") to nativeDir.resolve("gstreamer-1.0/libgst$it.so") to "\$ORIGIN/.."
						} +
						lib.resolve("gio/modules").listFiles { f -> f.extension == "so" }!!.map {
							it to nativeDir.resolve("gio-modules/${it.name}") to "\$ORIGIN/.."
						}
				copies.forEach { (files, rpath) ->
					val (src, dst) = files
					src.copyTo(dst, overwrite = true)
					run("patchelf", "--force-rpath", "--set-rpath", rpath, dst.path)
				}
				// Staged next to libFermata.so, which preloads it with RTLD_DEEPBIND (see DesktopJni.cpp);
				// System.loadLibrary("sqliteJni") then reuses that handle instead of a temp-extracted copy.
				ZipFile(sqliteJar.singleFile).use { zip ->
					zip.getInputStream(zip.getEntry("natives/linux_x64/libsqliteJni.so")).use { src ->
						nativeDir.resolve("libsqliteJni.so").outputStream().use(src::copyTo)
					}
				}
			}
			stamp.get().asFile.writeText("")
		}
	}

tasks.matching { it.name == "compileKotlin" || it.name == "checkRuntime" }.configureEach { dependsOn(":depends:jbr") }

// The task reads the JDK's jmods but declares only its path, so the pinned JBR stamp stands in for the contents.
tasks.withType<AbstractProguardTask>().configureEach {
	dependsOn(":depends:jbr")
	inputs.file(rootProject.file("depends/install/jbr/.fermata-stamp")).withPathSensitivity(PathSensitivity.NONE)
	outputs.cacheIf { true }
}

tasks.register<Exec>("verifyReleaseJars") {
	val proguard = tasks.named<AbstractProguardTask>("proguardReleaseJars")
	dependsOn(proguard)
	commandLine(
		"$desktopJavaHome/bin/java",
		file("src/verify/VerifyJars.java").path,
		proguard.get().destinationDir.get().asFile.path
	)
}

if (os.isLinux && nativeSupported) {
	val e2e = sourceSets.create("e2eTest")
	val app = sourceSets["main"].runtimeClasspath
	dependencies {
		add(e2e.implementationConfigurationName, app)
		add(e2e.implementationConfigurationName, libs.kotlin.testJunit)
	}
	val desktopSession = gradle.sharedServices.registerIfAbsent("desktopSession", DesktopSession::class) {}
	tasks.register<Test>("e2eTest") {
		group = "verification"
		description = "Runs desktop scenarios in a private KWin session."
		dependsOn("jar", jniBuild, adblockBuild, bundleGstreamer)
		testClassesDirs = e2e.output.classesDirs
		classpath = e2e.runtimeClasspath
		executable = "$desktopJavaHome/bin/java"
		forkEvery = 1
		maxParallelForks = 1
		outputs.upToDateWhen { false }
		testLogging.events("failed", "standardOut")
		usesService(desktopSession)
		val script = file("src/e2eTest/session.sh")
		val failures = layout.buildDirectory.dir("reports/e2eTest")
		val media = layout.buildDirectory.dir("e2eMedia")
		doFirst {
			val session = desktopSession.get()
			val env = session.start(script, nativeDir, failures.get().asFile)
			setEnvironment(env)
			jvmArgs(
				"--enable-native-access=ALL-UNNAMED",
				"--add-exports=java.desktop/sun.awt=ALL-UNNAMED",
				"-Djava.library.path=$nativeDir",
				"-XX:ErrorFile=${session.reports}/hs_err_pid%p.log"
			)
			systemProperty("user.home", env.getValue("HOME"))
			systemProperty("e2e.classpath", app.asPath)
			systemProperty("e2e.reports", session.reports.path)
			systemProperty("e2e.media", media.get().asFile.path)
		}
	}

	// JBR's AWT dlopen("libgio-2.0.so") otherwise picks system GIO while
	// GStreamer uses bundled GIO, corrupting process-wide GType initialization.
	tasks.withType<AbstractJLinkTask>().configureEach {
		doLast {
			val link = destinationDir.get().asFile.resolve("lib/libgio-2.0.so").toPath()
			val target = Path.of("../../app/resources/libgio-2.0.so.0")
			Files.createDirectories(link.parent)
			if (Files.isSymbolicLink(link)) {
				check(Files.readSymbolicLink(link) == target) { "Unexpected GIO link: $link" }
			} else {
				check(!Files.exists(link)) { "Unexpected GIO library: $link" }
				Files.createSymbolicLink(link, target)
			}
			// jlink copies jmod lib entries without the executable bit, and CEF aborts if it can't launch its helper.
			check(
				link.resolveSibling("jcef_helper").toFile().setExecutable(true, false)
			) { "Can't make jcef_helper executable" }
		}
	}
}

if (os.isWindows && nativeSupported) {
	tasks.withType<AbstractJLinkTask>().configureEach {
		doLast {
			// jlink's --strip-native-commands drops the jcef jmod's bin section, and CEF loads these from java.home/bin.
			val src = File(desktopJavaHome, "bin")
			val dst = destinationDir.get().asFile.resolve("bin")
			src
				.listFiles { f ->
					f.extension == "pak" ||
						f.name in setOf("icudtl.dat", "v8_context_snapshot.bin", "jcef_helper.exe", "jcef_helper.dll")
				}!!
				.forEach { it.copyTo(dst.resolve(it.name), overwrite = true) }
			src.resolve("locales").copyRecursively(dst.resolve("locales"), overwrite = true)
		}
	}
}

if (nativeSupported) {
	// Compose's packaging task does not track the resources copied by prepareAppResources.
	val distributable = Regex("create(Release)?DistributableImpl")
	tasks.matching { it.name.contains("prepareAppResources") || distributable.matches(it.name) }.configureEach {
		dependsOn(jniBuild, adblockBuild, bundleGstreamer)
		if (distributable.matches(name)) {
			inputs
				.dir(layout.buildDirectory.dir("compose/tmp/prepareAppResources"))
				.withPathSensitivity(PathSensitivity.RELATIVE)
		}
	}
	// \$APPDIR only expands in packaged launchers. A later -D wins, so unpackaged runs load from the build tree.
	tasks.withType<JavaExec>().configureEach { doFirst { jvmArgs("-Djava.library.path=${nativeDir.path}") } }
}
