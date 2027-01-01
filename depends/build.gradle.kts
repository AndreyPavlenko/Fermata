// Fetches external sources pinned in deps.txt (shallow, patched from patches/<name>/)
// and builds GStreamer with meson: static gst-full for Android, shared for Linux and Windows.
// Layout: src/<name> (clones), work/venv (tools), work/<flavor>/<target> (meson build dirs), install/<flavor>/<target>.
// Each flavor has its own dirs, so switching -Prelease does not rebuild everything.
import java.io.File
import java.net.URI
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

val flavor = rootProject.extra["flavor"] as String
val isRelease = flavor == "release"
val manifest = file("deps.txt")
val pluginList = file("gst-plugins.txt")
val patchesDir = file("patches")
val srcDir = file("src")
val workDir = file("work")
val installDir = file("install")
val isWindows = System.getProperty("os.name").startsWith("Windows")
val venv = workDir.resolve(if (isWindows) "venv/Scripts" else "venv/bin")
val gstSrc = srcDir.resolve("gstreamer")
val ffmpegOptions = gstSrc.resolve("subprojects/FFmpeg/meson_options.txt")
val mesonVersion = "1.9.1"
val cargoCVersion = "0.10.23" // last release building with rustc 1.94

fun venvTool(name: String) = venv.resolve(if (isWindows) "$name.exe" else name).path
val meson = venvTool("meson")

data class Dep(
	val name: String,
	val url: String,
	val branch: String?,
	val rev: String,
	val sha512: String?,
)

fun allDeps() =
	manifest.readLines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.map {
		val f = it.split(Regex("\\s+"))
		Dep(f[0], f[1], f[2].takeIf { b -> b != "-" }, f[3], f.getOrNull(4))
	}

fun deps() = allDeps().filter { it.sha512 == null }

fun binaryDeps() = allDeps().filter { it.sha512 != null }

val hostOs = if (isWindows) "windows" else "linux"
val isX64 = System.getProperty("os.arch") in listOf("amd64", "x86_64")

fun hostDep(prefix: String) = binaryDeps().firstOrNull { it.name == "$prefix-$hostOs-x64" && isX64 }

fun jbrUrl(
	dep: Dep,
	rev: String = dep.rev,
) = "https://cache-redirector.jetbrains.com/intellij-jbr/jbrsdk_jcef-${
	rev.replace(
		"b",
		"${dep.name.removePrefix("jbr")}-b",
	)
}.tar.gz"

// capture: return output (included in the failure message) instead of logging it.
fun run(
	dir: File,
	vararg cmd: String,
	capture: Boolean = true,
): String {
	val pb = ProcessBuilder(*cmd).directory(dir).redirectErrorStream(true)
	// cargo install --root always uses bin, which a Windows venv does not.
	pb.environment()["PATH"] =
		listOf(venv.path, venv.resolveSibling("bin").path)
			.distinct()
			.plus(System.getenv("PATH"))
			.joinToString(File.pathSeparator)
	val p = pb.start()
	val out = StringBuilder()
	p.inputStream.bufferedReader().forEachLine { if (capture) out.appendLine(it) else logger.lifecycle(it) }
	check(p.waitFor() == 0) { "Failed: ${cmd.joinToString(" ")}\n$out" }
	return out.toString()
}

fun patches(dep: Dep) =
	patchesDir.resolve(dep.name).listFiles { f -> f.extension == "patch" }.orEmpty().sortedBy {
		it.name
	}

// Shallow-fetches dep.rev and applies its patches unless the stamp matches. No network when up to date.
// Untracked files (e.g. added by patches) are kept unless the revision changes, so unchanged ones keep
// their mtimes and do not trigger meson regeneration.
fun fetch(dep: Dep) {
	val dir = srcDir.resolve(dep.name)
	val stamp = dir.resolve(".fermata-stamp")
	val key = (listOf(dep.rev) + patches(dep).map { it.name + ":" + it.readText().hashCode() }).joinToString("\n")
	val old = stamp.takeIf { it.isFile }?.readText()
	if (old == key) return
	logger.lifecycle("Fetching ${dep.name} ${dep.rev}")
	check(dir.canonicalFile.parentFile == srcDir.canonicalFile) { "Dependency source escapes $srcDir: $dir" }
	if (!dir.resolve(".git").isDirectory) {
		dir.deleteRecursively()
		dir.mkdirs()
		run(dir, "git", "init", "-q")
	}
	val gitDir = dir.resolve(".git")
	check(gitDir.canonicalFile == dir.canonicalFile.resolve(".git")) { "Dependency Git directory escapes $dir" }

	fun git(vararg args: String) =
		run(dir, "git", "--git-dir=${gitDir.absolutePath}", "--work-tree=${dir.absolutePath}", *args)
	if (runCatching { git("cat-file", "-e", "${dep.rev}^{commit}") }.isFailure) {
		git("fetch", "-q", "--depth", "1", dep.url, dep.rev)
	}

	fun checkout(clean: Boolean) {
		git("checkout", "-q", "-f", dep.rev)
		if (clean) git("clean", "-q", "-fd")
		patches(dep).filter { runCatching { git("apply", "-R", "--check", it.path) }.isFailure }.forEach {
			// Wrap subprojects exist only once downloaded, at the revision pinned by an earlier patch.
			Regex("^diff --git a/subprojects/([^/]+)/", RegexOption.MULTILINE)
				.findAll(it.readText())
				.map { m -> m.groupValues[1] }
				.distinct()
				.filter { s -> !dir.resolve("subprojects/$s").isDirectory }
				.forEach { s -> run(dir, meson, "subprojects", "download", s) }
			runCatching { git("apply", it.path) }
				.onFailure { e -> throw GradleException("Patch ${it.name} does not apply to ${dep.name} ${dep.rev}", e) }
		}
	}

	val clean = old?.lineSequence()?.first() != dep.rev
	runCatching { checkout(clean) }.onFailure { if (clean) throw it else checkout(true) }
	stamp.writeText(key)
}

val tools = tasks.register("tools") {
	description = "Installs meson, ninja and cargo-c into work/venv; adds rustup Android targets"
	val stamp = venv.resolve(".meson-$mesonVersion-cargo-c-$cargoCVersion")
	outputs.file(stamp)
	onlyIf { !stamp.isFile }
	doLast {
		run(projectDir, if (isWindows) "python" else "python3", "-m", "venv", "--clear", workDir.resolve("venv").path)
		run(projectDir, venvTool("pip"), "install", "-q", "meson==$mesonVersion", "ninja")
		run(projectDir, "rustup", "target", "add", *targets.mapNotNull { it.android?.first }.toTypedArray())
		run(projectDir, "cargo", "install", "--locked", "--root", venv.parent, "cargo-c@$cargoCVersion", capture = false)
		stamp.writeText("")
	}
}

// Downloads the binary dep from url, verifies its sha512 and extracts it into the emptied dir, unless the stamp matches.
fun binaryTask(
	name: String,
	dep: Dep?,
	dir: File,
	url: (Dep) -> String,
	extract: (archive: File, dir: File) -> Unit,
) = tasks.register(name) {
	description = "Downloads ${dep?.name ?: name} pinned in deps.txt"
	val stamp = dir.resolve(".fermata-stamp")
	inputs.property("sha512", dep?.sha512.orEmpty())
	outputs.file(stamp)
	onlyIf { dep == null || !stamp.isFile || stamp.readText() != dep.rev }
	doLast {
		checkNotNull(dep) { "No $name for ${System.getProperty("os.name")} ${System.getProperty("os.arch")} in $manifest" }
		val archive = workDir.resolve("$name.archive")
		workDir.mkdirs()
		logger.lifecycle("Downloading ${dep.name} ${dep.rev}")
		val digest = MessageDigest.getInstance("SHA-512")
		DigestInputStream(URI(url(dep)).toURL().openStream(), digest).use { input ->
			archive.outputStream().use { input.copyTo(it) }
		}
		val actual = HexFormat.of().formatHex(digest.digest())
		check(actual == dep.sha512) { "${dep.name} checksum mismatch: $actual" }
		dir.deleteRecursively()
		dir.mkdirs()
		extract(archive, dir)
		archive.delete()
		stamp.writeText(dep.rev)
	}
}

// Relative: Git Bash's GNU tar reads C: as a remote host.
fun untar(
	archive: File,
	dir: File,
) = run(dir, "tar", "xzf", archive.relativeTo(dir).invariantSeparatorsPath, "--strip-components=1")

// Extracts the files that dst maps to a path relative to dir; null skips one.
fun unzip(
	archive: File,
	dir: File,
	dst: (String) -> String?,
) = ZipFile(archive).use { zip ->
	zip.entries().asSequence().filter { !it.isDirectory }.forEach { e ->
		val f = dst(e.name)?.let { dir.resolve(it).canonicalFile } ?: return@forEach
		check(f.startsWith(dir.canonicalFile)) { "Archive entry escapes $dir: ${e.name}" }
		f.parentFile.mkdirs()
		zip.getInputStream(e).use { input -> f.outputStream().use { input.copyTo(it) } }
	}
}

binaryTask("jbr", hostDep("jbr"), installDir.resolve("jbr"), { jbrUrl(it) }, ::untar)

// Piper and Parakeet inference: shared libraries with headers, in install/onnxruntime/<platform> (see cmake/onnxruntime.cmake).
// NuGet ships all desktop platforms and headers in one archive.
val ortWinLib = Regex("runtimes/win-x64/native/onnxruntime\\.(dll|lib)")
binaryTask(
	"onnxruntime",
	binaryDeps().firstOrNull { it.name == "onnxruntime" && isX64 },
	installDir.resolve("onnxruntime/$hostOs-x64"),
	{
		"https://api.nuget.org/v3-flatcontainer/microsoft.ml.onnxruntime/" +
			"${it.rev}/microsoft.ml.onnxruntime.${it.rev}.nupkg"
	},
) { archive, dir ->
	unzip(archive, dir) {
		when {
			it.startsWith("build/native/include/") -> "include/${it.removePrefix("build/native/include/")}"
			isWindows && ortWinLib.matches(it) -> "lib/${it.substringAfterLast('/')}"
			!isWindows && it == "runtimes/linux-x64/native/libonnxruntime.so" -> "lib/libonnxruntime.so.1"
			else -> null
		}
	}
}

// Only the shipped ABIs, and not the Java binding's libonnxruntime4j_jni.so.
val ortAndroidLib = Regex("jni/(arm64-v8a|x86_64)/libonnxruntime\\.so")
binaryTask(
	"onnxruntimeAndroid",
	binaryDeps().firstOrNull { it.name == "onnxruntime-android" },
	installDir.resolve("onnxruntime/android"),
	{ "https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/${it.rev}/onnxruntime-android-${it.rev}.aar" },
) { archive, dir ->
	unzip(archive, dir) {
		when {
			it.startsWith("headers/") -> "include/${it.removePrefix("headers/")}"
			ortAndroidLib.matches(it) -> it
			else -> null
		}
	}
}

val fetch = tasks.register("fetch") {
	description = "Clones/updates dependency sources pinned in deps.txt"
	dependsOn(tools)
	inputs.file(manifest)
	inputs.dir(patchesDir)
	outputs.files(deps().map { srcDir.resolve("${it.name}/.fermata-stamp") })
	// mesonOptions() reads the options of this wrap before meson setup would download it.
	outputs.file(ffmpegOptions)
	doLast {
		deps().forEach(::fetch)
		if (!ffmpegOptions.isFile) run(gstSrc, meson, "subprojects", "download", "FFmpeg")
	}
}

// Needs node, so the output is committed rather than generated in every build.
tasks.register("adblockResources") {
	description = "Regenerates the bundled ad blocker scriptlets from the pinned uBlock Origin"
	dependsOn(fetch)
	val script = file("adblock-resources.mjs")
	val out = rootProject.file("shared/src/commonMain/composeResources/files/adblock-resources.json")
	doLast { logger.lifecycle(run(projectDir, "node", script.path, srcDir.resolve("uBlock").path, out.path)) }
}

// Compose resources dir of shared's jniMain. Dictionaries are compiled by running espeak-ng, so a host build
// makes them for every platform; the native builds link the same revision without data.
val espeakDataDir = layout.buildDirectory.dir("espeak-ng-data")
tasks.register("espeakData") {
	description = "Compiles espeak-ng-data on the host into files/espeak-ng-data.zip and .version"
	dependsOn(fetch)
	val rev = deps().first { it.name == "espeak-ng" }.rev
	inputs.property("rev", rev)
	outputs.dir(espeakDataDir)
	doLast {
		val build = workDir.resolve("espeak-ng")
		run(
			projectDir,
			"cmake",
			"-S",
			srcDir.resolve("espeak-ng").path,
			"-B",
			build.path,
			"-G",
			"Ninja",
			"-DCMAKE_MAKE_PROGRAM=${venvTool("ninja")}",
			"-DCMAKE_BUILD_TYPE=Release",
			"-DUSE_ASYNC=OFF",
			"-DUSE_MBROLA=OFF",
			"-DUSE_LIBSONIC=OFF",
			"-DUSE_LIBPCAUDIO=OFF",
			"-DUSE_KLATT=OFF",
			"-DUSE_SPEECHPLAYER=OFF",
			"-DENABLE_TESTS=OFF",
			"-DESPEAK_BUILD_MANPAGES=OFF",
		)
		run(projectDir, "cmake", "--build", build.path, "--target", "data")
		val data = build.resolve("espeak-ng-data")
		val files =
			espeakDataDir.get().asFile.resolve("files").apply {
				deleteRecursively()
				mkdirs()
			}
		ZipOutputStream(files.resolve("espeak-ng-data.zip").outputStream()).use { zip ->
			data.walkTopDown().filter { it.isFile }.sortedBy { it.path }.forEach { f ->
				zip.putNextEntry(ZipEntry("espeak-ng-data/${f.relativeTo(data).invariantSeparatorsPath}"))
				f.inputStream().use { it.copyTo(zip) }
			}
		}
		files.resolve("espeak-ng-data.version").writeText(rev)
	}
}

tasks.register("update") {
	description = "Bumps tracked deps.txt revisions to the remote branch heads and verifies patches"
	dependsOn(tools)
	doLast {
		val text =
			deps().fold(manifest.readText()) { text, dep ->
				val head =
					dep.branch?.let { run(projectDir, "git", "ls-remote", dep.url, "refs/heads/$it").substringBefore('\t') }
				if (head.isNullOrEmpty() || head == dep.rev) {
					text
				} else {
					text.replace(dep.rev, head).also { logger.lifecycle("${dep.name}: ${dep.rev} -> $head") }
				}
			}
		val jbr = binaryDeps().filter { it.name.startsWith("jbr-") }
		val first = jbr.first()
		// git's version sort puts 25.0.4b508 above 25.0.4.1b635, so compare padded components.
		val rev =
			run(projectDir, "git", "ls-remote", "--tags", "--refs", first.url, "refs/tags/jbr-release-${first.branch}.*")
				.lines()
				.filter { it.isNotEmpty() }
				.map { it.substringAfter("refs/tags/jbr-release-") }
				.maxBy { tag ->
					val (version, build) = tag.split('b')
					(version.split('.') + List(5) { "0" })
						.take(5)
						.plus(build.split('.'))
						.joinToString(".") { it.padStart(6, '0') }
				}
		manifest.writeText(
			if (rev == first.rev) {
				text
			} else {
				logger.lifecycle("jbr: ${first.rev} -> $rev")
				jbr.fold(text.replace(first.rev, rev)) { t, dep ->
					t.replace(dep.sha512!!, URI("${jbrUrl(dep, rev)}.checksum").toURL().readText().substringBefore(' '))
				}
			},
		)
		deps().forEach(::fetch)
	}
}

// <plugin> <module>[:<option>] [platform] [output] -> (plugin, module, option, platform, output)
data class Plugin(
	val name: String,
	val module: String,
	val option: String,
	val platform: String,
	val output: String,
)

val plugins =
	pluginList.readLines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.map {
		val f = it.split(Regex("\\s+"))
		val (module, option) = f[1].split(':').let { m -> m[0] to (m.getOrNull(1) ?: f[0]) }
		Plugin(f[0], module, option, f.getOrElse(2) { "all" }, f.getOrElse(3) { f[0] })
	}

class Target(
	val name: String,
	val android: Pair<String, String>? = null,
) { // android: triple to cpu
	val windows = name.startsWith("windows")
}

val targets =
	listOf(
		Target("linux-x64"),
		Target("windows-x64"),
		Target("android-arm64", "aarch64-linux-android" to "aarch64"),
		Target("android-x86_64", "x86_64-linux-android" to "x86_64"),
	)

val ndkDir by lazy {
	val props =
		Properties().apply {
			rootProject
				.file("local.properties")
				.takeIf { it.isFile }
				?.reader()
				?.use(::load)
		}
	val sdk =
		props.getProperty("sdk.dir") ?: System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
			?: throw GradleException("Android SDK not found: set sdk.dir in local.properties or ANDROID_HOME")
	File(sdk, "ndk/${libs.versions.android.ndk.get()}")
}

// Linux: build every dependency with a wrap from source (one GLib in the process), except
// system-integration libraries that must match the host drivers.
val systemWraps = setOf("libva", "libdrm", "wayland-protocols")

// Rewriting an unchanged machine file would make meson regenerate the whole build.
fun File.writeIfChanged(text: String) =
	apply {
		parentFile.mkdirs()
		if (!isFile || readText() != text) writeText(text)
	}

fun crossFile(t: Target): File {
	val (triple, cpu) = t.android!!
	val tc = ndkDir.resolve("toolchains/llvm/prebuilt/linux-x86_64/bin")
	check(tc.isDirectory) { "NDK ${ndkDir.name} not installed: $ndkDir" }
	val api =
		libs.versions.android.minSdk
			.get()

	// Meson only adds ccache by itself to native compilers. Opt-in: a changed compiler command rebuilds everything.
	fun compiler(name: String) =
		if (providers.gradleProperty("ccache").isPresent) "['ccache', '$tc/$name']" else "'$tc/$name'"

	val text =
		"""
		[binaries]
		c = ${compiler("$triple$api-clang")}
		cpp = ${compiler("$triple$api-clang++")}
		ar = '$tc/llvm-ar'
		strip = '$tc/llvm-strip'
		ranlib = '$tc/llvm-ranlib'
		nm = '$tc/llvm-nm'
		objcopy = '$tc/llvm-objcopy'
		pkg-config = 'pkg-config'
		rust = ['rustc', '--target', '$triple', '-C', 'linker=$tc/$triple$api-clang']
		[properties]
		pkg_config_libdir = '/nonexistent'
		[host_machine]
		system = 'android'
		subsystem = 'android'
		kernel = 'linux'
		cpu_family = '$cpu'
		cpu = '$cpu'
		endian = 'little'
		""".trimIndent()
	return workDir.resolve("${t.name}.ini").writeIfChanged(text)
}

// A machine file, as FFmpeg embeds -D flags in FFMPEG_CONFIGURATION, which gets too long for rc.exe (RC1011).
val ffmpegIniFile = workDir.resolve("ffmpeg.ini")

fun ffmpegIni(): String {
	val hw = Regex("_(at|mediacodec|cuvid|v4l2m2m|qsv|rkmpp|mmal|vaapi|vdpau|videotoolbox|amf|omx)_decoder$")
	val names =
		Regex("""^option\('([a-z0-9_]+_(?:decoder|parser))'""", RegexOption.MULTILINE)
			.findAll(ffmpegOptions.readText())
			.map { it.groupValues[1] }
			.filter { !it.startsWith("lib") && !hw.containsMatchIn(it) }
	return buildList {
		// shortcut: all built-in FFmpeg decoders/parsers; ceiling = binary size, upgrade path = curated list.
		add("decoders")
		add("parsers")
		// AAC encoder for Chromecast HLS audio (avenc_aac).
		add("aac_encoder")
		addAll(names)
	}.joinToString("\n", "[FFmpeg:project options]\n", "\n") { "$it = 'enabled'" }
}

fun mesonOptions(t: Target): List<String> =
	buildList {
		val platforms =
			if (t.android != null) {
				setOf("all", "android")
			} else {
				setOf("all", "desktop", if (t.windows) "windows" else "linux")
			}
		addAll(
			listOf(
				"--prefix=${installDir.resolve("$flavor/${t.name}")}",
				"--libdir=lib",
				"--buildtype=${if (isRelease) "release" else "debugoptimized"}",
				"-Dauto_features=disabled",
				"-Dbase=enabled",
				"-Dgood=enabled",
				"-Dbad=enabled",
				"-Dugly=enabled",
				"-Dlibav=enabled",
				"-Drs=enabled",
				"-Dtls=enabled",
				"-Dorc=enabled",
				"-Ddevtools=disabled",
				"-Dges=disabled",
				"-Drtsp_server=disabled",
				"-Dpython=disabled",
				"-Dlibnice=disabled",
				"-Dtools=disabled",
				"-Dtests=disabled",
				"-Dexamples=disabled",
				"-Dintrospection=disabled",
				"-Dnls=disabled",
				"-Ddoc=disabled",
				"-Dgst-plugins-bad:gl=enabled",
				"-Dglib-networking:openssl=enabled",
				// Windows uses Pango's DirectWrite backend.
				*if (t.windows) {
					arrayOf("-Dpango:fontconfig=disabled", "-Dpango:freetype=disabled", "-Dcairo:dwrite=enabled")
				} else {
					arrayOf("-Dpango:fontconfig=enabled", "-Dpango:freetype=enabled")
				},
				"-Dpango:cairo=enabled",
				"-Dcairo:png=enabled",
				"-Dlibxml2:output=enabled",
				"-Dlibxml2:push=enabled",
				"-Dlibxml2:xpath=enabled",
				"-Dlibxml2:sax1=enabled",
				// "auto" links the build host's ICU or libidn2, which the bundle and the Flatpak runtime may not provide.
				"-Dlibpsl:runtime=no",
			),
		)
		plugins
			.filter { it.platform in platforms }
			.map { it.module to it.option }
			.distinct()
			.filter { (module) -> module != "core" && module != "libav" }
			.forEach { (module, option) -> add("-Dgst-plugins-$module:$option=enabled") }
		// Meson ignores subproject options of a native file in a cross build.
		add("--${if (t.android != null) "cross" else "native"}-file=$ffmpegIniFile")
		if (t.android != null) {
			addAll(
				listOf(
					"--cross-file=${workDir.resolve("${t.name}.ini")}",
					"-Ddefault_library=static",
					"-Dgst-full=enabled",
					"-Dgst-full-target-type=static_library",
					"-Dgst-full-plugins=*",
					"-Dgst-plugins-base:gl_api=gles2",
					"-Dgst-plugins-base:gl_platform=egl",
					"-Dgst-plugins-base:gl_winsys=android",
					"-Dvpx:cpu_features_path=${ndkDir.resolve("sources/android/cpufeatures")}",
				),
			)
		} else {
			add("-Ddefault_library=shared")
			// adaptivedemux2's own SoupSession only sees a proxy through the default GIO resolver.
			add("-Dglib-networking:environment_proxy=enabled")
			// libsoup loads SQLite at runtime; a shared sqlite3 is excluded from the
			// Linux bundle to avoid interposing sqliteJni's embedded SQLite.
			if (!t.windows) {
				add("-Dsqlite3:default_library=static")
				add("-Dc_link_args=['-Wl,--exclude-libs=libsqlite3.a']")
			} else {
				add("-Dvpx:default_library=static") // libvpx rejects shared MSVC builds
			}
			add("-Dgst-full=disabled")
			if (!t.windows) add("-Dgst-plugins-base:x11=enabled")
			val wraps =
				gstSrc
					.resolve("subprojects")
					.listFiles { f -> f.extension == "wrap" }
					.orEmpty()
					.map { it.nameWithoutExtension }
					.filter { it !in systemWraps }
					.sorted()
			add("--force-fallback-for=${wraps.joinToString(",")}")
		}
	}

// Ends with the ini text: option files keep the same path when their content changes.
fun mesonKey(t: Target) = (mesonOptions(t) + ffmpegIni()).joinToString("\n")

targets.forEach { t ->
	val name = "gst" + t.name.split('-').joinToString("") { it.replaceFirstChar(Char::uppercase) }
	tasks.register(name) {
		description = "Builds GStreamer for ${t.name} into install/$flavor/${t.name}"
		dependsOn(tools, fetch)
		val build = workDir.resolve("$flavor/${t.name}")
		val stamp = installDir.resolve("$flavor/${t.name}/.fermata-stamp")
		inputs.file(gstSrc.resolve(".fermata-stamp")).optional()
		inputs.file(pluginList)
		// Lazy: the options depend on sources that fetch downloads.
		inputs.property("mesonOptions", provider { mesonKey(t) })
		inputs.property("release", isRelease)
		if (t.android != null) {
			inputs.property(
				"ndk",
				libs.versions.android.ndk
					.get(),
			)
		}
		outputs.file(stamp)

		// Identifies the installed build when Gradle has no history, as on a CI cache restore.
		fun installKey() =
			(
				listOf(mesonKey(t), gstSrc.resolve(".fermata-stamp").readText()) +
					if (t.android != null) {
						listOf(
							libs.versions.android.ndk
								.get(),
							libs.versions.android.minSdk
								.get(),
						)
					} else {
						emptyList()
					}
			).joinToString("\n")
		onlyIf { !stamp.isFile || stamp.readText() != installKey() }
		doLast {
			if (t.android != null) crossFile(t)
			val ini = ffmpegIni()
			ffmpegIniFile.writeIfChanged(ini)
			val opts = mesonOptions(t)
			val key = mesonKey(t)
			val optsFile = build.resolve(".fermata-options")
			val setup = {
				build.deleteRecursively()
				run(gstSrc, meson, "setup", build.path, *opts.toTypedArray())
			}
			when {
				!build.resolve("build.ninja").isFile -> {
					setup()
				}

				// Reconfigure does not re-read machine files.
				!optsFile.readText().endsWith(ini) -> {
					setup()
				}

				// Reconfigure rejects options of subprojects not configured before (e.g. newly enabled ugly).
				optsFile.readText() != key -> {
					runCatching {
						run(gstSrc, meson, "setup", "--reconfigure", build.path, *opts.toTypedArray())
					}.onFailure { setup() }
				}
			}
			optsFile.writeText(key)
			run(gstSrc, venvTool("ninja"), "-C", build.path, capture = false)
			// MSVC keeps debug info out of the DLLs, and strip on the PATH is a MinGW one.
			val strip = if (t.android == null && !t.windows) arrayOf("--strip") else emptyArray()
			run(gstSrc, meson, "install", "-C", build.path, "--only-changed", "--quiet", *strip)
			stamp.writeText(installKey())
		}
	}
}
