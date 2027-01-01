import com.android.build.api.dsl.ApplicationExtension
import java.util.Properties

group = "me.aap.fermata"
version = libs.versions.appVersionName.get() +
	runCatching {
		"-" +
			providers
				.exec { commandLine("git", "rev-parse", "--short", "HEAD") }
				.standardOutput.asText
				.get()
				.trim()
	}.getOrDefault("")

plugins {
	alias(libs.plugins.androidApplication) apply false
	alias(libs.plugins.androidKmpLibrary) apply false
	alias(libs.plugins.composeMultiplatform) apply false
	alias(libs.plugins.composeCompiler) apply false
	alias(libs.plugins.kotlinJvm) apply false
	alias(libs.plugins.kotlinMultiplatform) apply false
	alias(libs.plugins.kotlinSerialization) apply false
}

/** Build and native dependency dirs are per flavor, so switching -Prelease does not rebuild everything. */
val flavor = if (providers.gradleProperty("release").isPresent) "release" else "debug"
extra.set("flavor", flavor)

// Play builds (bundle*, desktop) exclude Android Auto; APK builds include it under the ".auto" package.
extra.set(
	"auto",
	gradle.startParameter.taskNames.let { names ->
		val (desktop, other) = names.partition { it.removePrefix(":").startsWith("desktopApp:") }
		val play = desktop.isNotEmpty() || other.any { it.substringAfterLast(':').startsWith("bundle") }
		val apk = other.any { it.substringAfterLast(':').run { startsWith("assemble") || startsWith("install") } }
		check(!(play && apk)) { "bundle*/desktop and Android assemble*/install* tasks can't run in one build: $names" }
		!play
	}
)

extra.set("donate", gradle.startParameter.taskNames.none { it.substringAfterLast(':').startsWith("bundle") })

/** Optional native modules of cmake/modules.cmake. -Pdisable=a[,b] drops them; all are on by default. */
val modules = listOf("piper", "parakeet", "smb", "vulkan")
val disabled =
	providers.gradleProperty("disable").orNull?.split(',')?.map(String::trim).orEmpty().onEach {
		check(it in modules) { "Unknown module '$it' in -Pdisable, allowed: $modules" }
	}
extra.set("modules", modules.associateWith { it !in disabled })

layout.buildDirectory.set(file("build/$flavor"))

val versions = libs.versions
val localProps =
	Properties().apply {
		file("local.properties")
			.takeIf { it.isFile }
			?.inputStream()
			?.use { load(it) }
	}

subprojects {
	layout.buildDirectory.set(
		rootProject.layout.buildDirectory.dir(project.name)
	)
	tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
		compilerOptions.allWarningsAsErrors.set(true)
	}
	plugins.withId("com.android.application") {
		configure<ApplicationExtension> {
			compileSdk {
				version =
					versions.android.compileSdk.get().split('.').let { (major, minor) ->
						release(major.toInt()) { minorApiLevel = minor.toInt() }
					}
			}
			defaultConfig {
				minSdk =
					versions.android.minSdk
						.get()
						.toInt()
				targetSdk =
					versions.android.targetSdk
						.get()
						.toInt()
				versionCode = versions.appVersionCode.get().toInt()
				versionName = rootProject.version.toString()
			}
			// Kotlin's jvmTarget defaults to targetCompatibility.
			compileOptions {
				sourceCompatibility = JavaVersion.VERSION_17
				targetCompatibility = JavaVersion.VERSION_17
			}
			localProps.getProperty("storeFile")?.let { path ->
				val key =
					signingConfigs.create("release") {
						storeFile = file(path)
						storePassword = localProps.getProperty("storePassword")
						keyAlias = localProps.getProperty("keyAlias")
						keyPassword = localProps.getProperty("keyPassword")
					}
				buildTypes.configureEach { signingConfig = key }
			}
		}
	}
}

tasks.register<Delete>("cleanAll") {
	delete(rootProject.layout.buildDirectory)
}
