plugins {
	alias(libs.plugins.kotlinMultiplatform)
	alias(libs.plugins.kotlinSerialization)
	alias(libs.plugins.composeMultiplatform)
	alias(libs.plugins.composeCompiler)
	alias(libs.plugins.androidKmpLibrary)
}

@Suppress("UNCHECKED_CAST")
val modules = rootProject.extra["modules"] as Map<String, Boolean>

val generateBuildConfig =
	tasks.register("generateBuildConfig") {
		val pkg = rootProject.group.toString()
		val localeDir = Regex("[a-z]{2,3}(-r[A-Z]{2})?")
		val languages =
			file("src/commonMain/composeResources")
				.listFiles()
				.orEmpty()
				.filter {
					it.isDirectory && (it.name == "values" || it.name.startsWith("values-")) &&
						it.resolve("strings.xml").isFile
				}
				.mapNotNull { dir ->
					when (val q = dir.name.removePrefix("values").removePrefix("-")) {
						"" -> "en"

						else -> when {
							q.startsWith("b+") -> q.removePrefix("b+").replace('+', '-')
							q.matches(localeDir) -> q.replace("-r", "-")
							else -> null
						}
					}
				}.distinct()
				.sorted()
		val fields =
			mapOf(
				"APP_NAME" to "\"${rootProject.name}\"",
				// Without the git hash of rootProject.version, so a commit doesn't recompile every module.
				"VERSION" to "\"${libs.versions.appVersionName.get()}\"",
				"DEBUG" to "${!project.hasProperty("release")}",
				"AUTO" to "${rootProject.extra["auto"]}",
				"DONATE" to "${rootProject.extra["donate"]}",
				"LANGUAGES" to "\"${languages.joinToString(",")}\""
			) + listOf("piper", "parakeet", "vulkan").associate { it.uppercase() to "${modules[it]}" }
		inputs.properties(fields)
		val out = layout.buildDirectory.dir("gen/${pkg.replace('.', '/')}")
		outputs.dir(out)
		doLast {
			out.get().asFile.run {
				deleteRecursively()
				mkdirs()
				resolve("BuildConfig.kt").writeText(
					fields.entries.joinToString(
						"",
						"package $pkg\n\nobject BuildConfig {\n",
						"}\n"
					) { (k, v) -> "\tconst val $k = $v\n" }
				)
			}
		}
	}

kotlin {
	jvm()
	android {
		namespace = "me.aap.fermata.shared"
		compileSdk {
			version =
				libs.versions.android.compileSdk.get().split('.').let { (major, minor) ->
					release(major.toInt()) { minorApiLevel = minor.toInt() }
				}
		}
		minSdk =
			libs.versions.android.minSdk
				.get()
				.toInt()
		androidResources.enable = true
		withHostTest {}
		// Must match androidApp, otherwise public inline functions (e.g. Log) can't be inlined there.
		compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
	}

	// JVM-based platform code (GStreamer JNI wrappers), shared by jvm and android targets: jniMain/jniTest.
	@OptIn(org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class)
	applyDefaultHierarchyTemplate {
		common {
			group("jni") {
				withJvm()
				withCompilations { it.platformType == org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.androidJvm }
			}
		}
	}

	sourceSets {
		commonMain.configure {
			kotlin.srcDir(generateBuildConfig)
		}
		commonMain.dependencies {
			implementation(libs.compose.runtime)
			implementation(libs.compose.foundation)
			implementation(libs.compose.material3)
			implementation(libs.compose.ui)
			implementation(libs.compose.components.resources)
			implementation(libs.material.icons.extended)
			implementation(libs.androidx.lifecycle.viewmodelCompose)
			implementation(libs.androidx.lifecycle.runtimeCompose)
			implementation(libs.androidx.navigation3.ui)
			implementation(libs.androidx.lifecycle.viewmodelNavigation3)
			implementation(libs.okio)
			implementation(libs.ktor.client.core)
			implementation(libs.ktor.client.cio)
			implementation(libs.androidx.sqlite.bundled)
			implementation(libs.kotlinx.serialization.json)
		}
		named("jniMain").dependencies {
			implementation(libs.xz)
		}
		androidMain.dependencies { implementation(libs.androidx.activity.compose) }
		commonTest.dependencies {
			implementation(libs.kotlin.test)
			implementation(libs.kotlinx.coroutinesTest)
			implementation(libs.compose.ui.test)
		}
		jvmTest.dependencies { implementation(libs.compose.ui) }
	}
}

// GstPlayerJniTest loads the desktop libFermata of :desktopApp:jniBuild (skipped without it) in a JVM of its own:
// one that loaded the system GLib first (AWT/GTK of the UI tests) cannot load the bundled GStreamer.
val jniTests = "me.aap.fermata.player.GstPlayerJniTest"
val jvmTest = tasks.named<Test>("jvmTest") { filter.excludeTestsMatching(jniTests) }
val jvmJniTest =
	tasks.register<Test>("jvmJniTest") {
		testClassesDirs = jvmTest.get().testClassesDirs
		classpath = jvmTest.get().classpath
		filter.includeTestsMatching(jniTests)
		val platform = if (System.getProperty("os.name").startsWith("Windows")) "windows-x64" else "linux-x64"
		systemProperty(
			"java.library.path",
			rootProject.layout.buildDirectory
				.dir("desktopApp/resources/$platform")
				.get()
				.asFile.path
		)
	}
jvmTest { finalizedBy(jvmJniTest) }

// Compose UI tests need Robolectric on Android host tests; they run on jvm only.
tasks.withType<Test>().matching { it.name.endsWith("HostTest") }.configureEach { enabled = false }

// files/version, the full version with git hash, and files/licenses.txt, all legal texts for the Licenses screen.
// files/ have no accessors, so a commit recompiles nothing.
val generateFiles =
	tasks.register("generateFiles") {
		val version = rootProject.version.toString()
		val notice =
			"""
			${rootProject.name} ${libs.versions.appVersionName.get()}
			Copyright (C) Andrey Pavlenko

			This program is free software: you can redistribute it and/or modify it under the terms of the
			GNU General Public License as published by the Free Software Foundation, either version 3 of the
			License, or (at your option) any later version.

			This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without
			even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
			General Public License for more details.

			The source code of this version, to which the relative links below refer, is at
			https://github.com/AndreyPavlenko/Fermata/tree/v${libs.versions.appVersionName.get()}
			""".trimIndent()
		val texts = listOf("THIRD_PARTY_NOTICES.md", "LICENSE", "THIRD_PARTY_LICENSES.txt").map(rootProject::file)
		inputs.property("version", version)
		inputs.files(texts).withPathSensitivity(PathSensitivity.NAME_ONLY)
		val out = layout.buildDirectory.dir("gen/files")
		outputs.dir(out)
		doLast {
			out.get().asFile.resolve("files").run {
				mkdirs()
				resolve("version").writeText(version)
				resolve("licenses.txt").writeText((listOf(notice) + texts.map { it.readText().trim() }).joinToString("\n\n"))
			}
		}
	}

compose.resources {
	publicResClass = true
	// Leaf source sets: customDirectory replaces the dir, and jniMain may hold espeak data.
	listOf("jvmMain", "androidMain").forEach {
		customDirectory(
			it,
			generateFiles.map { t ->
				layout.projectDirectory.dir(t.outputs.files.singleFile.path)
			}
		)
	}
}

// Piper's espeak-ng-data, generated: files/espeak-ng-data.{zip,version}.
if (modules.getValue("piper")) {
	evaluationDependsOn(":depends")
	compose.resources {
		customDirectory(
			"jniMain",
			project(":depends").tasks.named("espeakData").map { layout.projectDirectory.dir(it.outputs.files.singleFile.path) }
		)
	}
} else {
	// Compose copies rather than syncs Android assets, leaving Piper data after switching to -Pdisable=piper.
	tasks.matching { it.name == "copyAndroidMainComposeResourcesToAndroidAssets" }.configureEach {
		doFirst {
			outputs.files.asFileTree
				.matching { include("**/files/espeak-ng-data.zip", "**/files/espeak-ng-data.version") }
				.forEach { check(it.delete()) { "Could not remove stale asset $it" } }
		}
	}
}
