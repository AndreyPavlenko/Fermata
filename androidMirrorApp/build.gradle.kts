plugins {
	alias(libs.plugins.androidApplication)
	alias(libs.plugins.composeMultiplatform)
	alias(libs.plugins.composeCompiler)
}

val sharedDir = project(":shared").projectDir

android {
	namespace = "me.aap.fermata.mirror"
	defaultConfig.applicationId = namespace
	buildFeatures.resValues = true

	// Of :shared, not used here: the Piper and other data. The string resources are *.cvr.
	androidResources.ignoreAssetsPattern = "espeak-ng-data.*:*.bin:*.json"
	packaging.jniLibs.excludes += "**/libsqliteJni.so"

	buildTypes {
		getByName("release") {
			isMinifyEnabled = true
			isShrinkResources = true
			proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), sharedDir.resolve("rules.pro"))
		}
	}

	flavorDimensions += "mode"
	productFlavors {
		create("auto") {
			resValue("string", "app_name", "Fermata Mirror")
			resValue("color", "ic_launcher_background", "#00897B")
			proguardFile(sharedDir.resolve("src/auto/rules.pro"))
		}
		create("fs") {
			applicationIdSuffix = ".fs"
			resValue("string", "app_name", "FS Fermata Mirror")
			resValue("color", "ic_launcher_background", "#8E24AA")
		}
	}
	sourceSets["auto"].kotlin.directories += "../shared/src/auto/java"
	sourceSets["fs"].kotlin.directories += "../shared/src/immersive/java"
}

dependencies {
	implementation(projects.shared)
	implementation(libs.androidx.activity.compose)
	implementation(libs.androidx.lifecycle.runtimeCompose)
	implementation(libs.compose.foundation)
	implementation(libs.compose.material3)
	implementation(libs.hiddenapibypass)
	implementation(libs.material.icons.extended)
	implementation(libs.okio)
}
