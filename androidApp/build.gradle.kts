plugins {
	alias(libs.plugins.androidApplication)
	alias(libs.plugins.composeMultiplatform)
	alias(libs.plugins.composeCompiler)
	alias(libs.plugins.kotlinSerialization)
}

val packageId = "me.aap.fermata"
val auto = rootProject.extra["auto"] as Boolean

@Suppress("UNCHECKED_CAST")
val modules = rootProject.extra["modules"] as Map<String, Boolean>
val allAbis = listOf("arm64-v8a", "x86_64")

/** -PABI=a[,b]: one APK per ABI. */
val abis =
	providers.gradleProperty("ABI").orNull?.split(',')?.map(String::trim)?.onEach {
		check(it in allAbis) { "Unsupported ABI '$it', allowed: $allAbis" }
	}
val buildAbis = abis ?: allAbis

android {
	namespace = packageId
	ndkVersion =
		libs.versions.android.ndk
			.get()

	buildFeatures.resValues = true

	sourceSets["main"].manifest.srcFile("src/AndroidManifest.xml")
	sourceSets["main"].res.directories += "src/res"
	sourceSets["main"].java.directories +=
		rootProject.file("depends/src/gstreamer/subprojects/gst-plugins-bad/sys/androidmedia").path
	// Build-type source sets, since only they can add a manifest overlay.
	if (auto) {
		for (type in listOf("debug", "release")) {
			sourceSets[type].manifest.srcFile("src/auto/AndroidManifest.xml")
			sourceSets[type].kotlin.directories += listOf("src/auto/java", "../shared/src/auto/java")
			sourceSets[type].res.directories += "src/auto/res"
		}
	} else {
		sourceSets["main"].kotlin.directories += "src/noauto/java"
	}

	defaultConfig {
		applicationId = if (auto) "$packageId.aa" else packageId
		resValue("string", "search_authority", "$applicationId.search")

		// whisper.cpp on 32-bit ARM is unusably slow and FFmpeg's ASM is only
		// PIC-safe on armeabi-v7a (which we don't ship), so we only build the
		// two 64-bit ABIs: real devices (arm64-v8a) and the emulator (x86_64).
		externalNativeBuild {
			cmake {
				abiFilters += buildAbis
				arguments(
					"-DSRC_DIR=${project(":shared").file("src/jniMain/cpp").absolutePath}",
					"-DGST_ROOT=${rootProject.file("depends/install/${rootProject.extra["flavor"]}").absolutePath}"
				)
				modules.forEach { (name, on) -> arguments("-DFERMATA_${name.uppercase()}=${if (on) "ON" else "OFF"}") }
			}
		}
	}

	if (abis != null) {
		splits {
			abi {
				isEnable = true
				reset()
				include(*abis.toTypedArray())
				isUniversalApk = false
			}
		}
	}

	packaging {
		resources {
			excludes += "/META-INF/{AL2.0,LGPL2.1}"
		}
		// ggml scans a directory for its CPU backends, so libraries must be extracted.
		jniLibs.useLegacyPackaging = true
		// whisper.cpp's own Parakeet, which nothing links: ai/stt/parakeet uses onnxruntime.
		jniLibs.excludes += "**/libparakeet.so"
	}

	buildTypes {
		getByName("release") {
			isMinifyEnabled = true
			isShrinkResources = true
			proguardFiles(
				getDefaultProguardFile("proguard-android-optimize.txt"),
				project(":shared").file("rules.pro"),
				"rules.pro"
			)
			if (auto) proguardFile(project(":shared").file("src/auto/rules.pro"))
		}
	}

	externalNativeBuild {
		cmake {
			path(file("src/cpp/CMakeLists.txt"))
			version = "3.22.1"
		}
	}
}

val adblockCrate = project(":shared").file("src/jniMain/rust/adblock")
val adblockLibs =
	layout.buildDirectory
		.dir("generated/adblock/jniLibs")
		.get()
		.asFile
android.sourceSets["main"].jniLibs.directories += adblockLibs.path
val adblockBuild =
	mapOf("arm64-v8a" to "aarch64-linux-android", "x86_64" to "x86_64-linux-android")
		.filterKeys(buildAbis::contains)
		.map { (abi, target) ->
			tasks.register<Exec>("adblock-$abi") {
				val out =
					layout.buildDirectory
						.dir("cargo")
						.get()
						.asFile
				val bin =
					androidComponents.sdkComponents.sdkDirectory.get().asFile.resolve(
						"ndk/${libs.versions.android.ndk.get()}/toolchains/llvm/prebuilt/linux-x86_64/bin"
					)
				val prefix = "CARGO_TARGET_${target.uppercase().replace('-', '_')}"
				workingDir(adblockCrate)
				environment("CARGO_TARGET_DIR", out.path)
				environment("${prefix}_LINKER", bin.resolve("$target${libs.versions.android.minSdk.get()}-clang").path)
				environment("${prefix}_RUSTFLAGS", "-C link-arg=-Wl,-z,max-page-size=16384")
				commandLine("cargo", "build", "--release", "--locked", "--target", target)
				doLast {
					out
						.resolve(
							"$target/release/libfermata_adblock.so"
						).copyTo(adblockLibs.resolve("$abi/libfermata_adblock.so"), overwrite = true)
				}
			}
		}

// Dependency sources (androidmedia Java, CMake inputs) and GStreamer builds precede everything.
tasks.named("preBuild") {
	dependsOn(adblockBuild)
	buildAbis.forEach { dependsOn(if (it == "x86_64") ":depends:gstAndroidX86_64" else ":depends:gstAndroidArm64") }
	if (modules.getValue("piper") || modules.getValue("parakeet")) dependsOn(":depends:onnxruntimeAndroid")
	if (modules.getValue("piper")) dependsOn(":depends:espeakData")
}

if (abis != null) {
	androidComponents.onVariants { v ->
		v.outputs.forEach { o ->
			val abi =
				o.filters
					.first {
						it.filterType == com.android.build.api.variant.FilterConfiguration.FilterType.ABI
					}.identifier
			(o as com.android.build.api.variant.impl.VariantOutputImpl).outputFileName.set(
				"Fermata-${rootProject.version}-$abi.apk"
			)
		}
	}
}

dependencies {
	implementation(projects.shared)
	implementation(libs.androidx.activity.compose)
	implementation(libs.media3.session)
	implementation(libs.androidx.webkit)
	implementation(libs.compose.foundation)
	implementation(libs.compose.material3)
	implementation(libs.material.icons.extended)
	implementation(libs.androidx.navigation3.ui)
	implementation(libs.androidx.lifecycle.runtimeCompose)
	implementation(libs.kotlinx.serialization.json)
	implementation(libs.okio)
	implementation(libs.compose.uiToolingPreview)
	testImplementation(libs.kotlin.test)
	testImplementation(libs.kotlin.testJunit)
}
