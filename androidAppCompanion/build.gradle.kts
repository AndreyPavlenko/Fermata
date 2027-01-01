plugins {
	alias(libs.plugins.androidApplication)
}

android {
	namespace = "me.aap.fermata.companion"
	defaultConfig.applicationId = namespace
	sourceSets["main"].kotlin.directories += "../shared/src/immersive/java"
	// Only the legal texts of :shared, which is not used here.
	sourceSets["main"].assets.directories +=
		rootProject.layout.buildDirectory
			.dir("shared/gen/files/files")
			.get()
			.asFile.path
}

tasks.named("preBuild") { dependsOn(":shared:generateFiles") }
