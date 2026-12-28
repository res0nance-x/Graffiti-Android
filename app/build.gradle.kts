import java.io.File
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Properties
import javax.inject.Inject
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

plugins {
	alias(libs.plugins.android.application)
}

// Load optional machine-local overrides (e.g., graffitiCoreDir / r3Dir) without touching tracked files.
val localProps = Properties().apply {
	val f = rootProject.file("local.properties")
	if (f.exists()) f.inputStream().use { load(it) }
}

// Resolves a dependency repo directory in order: -P Gradle property, local.properties, then the default submodule path.
fun resolveExternalDir(propName: String, defaultRelativePath: String): File {
	val configured = providers.gradleProperty(propName).orNull
		?: localProps.getProperty(propName)
	return if (!configured.isNullOrBlank()) {
		val f = File(configured)
		if (f.isAbsolute) f else rootProject.file(configured)
	} else {
		rootProject.file(defaultRelativePath)
	}
}

// Reminder: submodules pin a specific commit SHA, so pushing to GraffitiCore does NOT update Android automatically.
// To pull in the latest GraffitiCore commit, run from the repo root (then commit & push the updated pointer):
//   git submodule update --remote external/GraffitiCore
val graffitiCoreDir = resolveExternalDir("graffitiCoreDir", "external/GraffitiCore")
val r3Dir = resolveExternalDir("r3Dir", "external/R3")
val webAssetsDir = graffitiCoreDir.resolve("src/main/resources/web")

android {
	namespace = "r3.graffiti"
	compileSdk = 37

	val buildTime = ZonedDateTime.now()
	// Android requires a positive Int versionCode; yyMMddHH (e.g. 26122810) increments automatically with no manual file.
	val generatedVersionCode = buildTime.format(DateTimeFormatter.ofPattern("yyMMddHH")).toInt()
	val generatedVersionName = buildTime.format(DateTimeFormatter.ofPattern("yyyy-MM-dd:HH"))

	defaultConfig {
		applicationId = "r3.graffiti"
		minSdk = 33
		targetSdk = 37
		versionCode = generatedVersionCode
		versionName = generatedVersionName

		testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
	}

	dependenciesInfo {
		includeInApk = false
		includeInBundle = false
	}

	buildTypes {
		release {
			isMinifyEnabled = false
			isShrinkResources = false
			ndk {
				debugSymbolLevel = "FULL"
			}
		}
	}
	compileOptions {
		sourceCompatibility = JavaVersion.VERSION_11
		targetCompatibility = JavaVersion.VERSION_11
	}

	sourceSets {
		getByName("main") {
			// Register both java and kotlin directories directly from the submodules/overrides.
			// AGP 9 feeds them separately (javac vs kotlinc), and R3 keeps some .java files under src/main/kotlin.
			java.directories.add(graffitiCoreDir.resolve("src/main/kotlin").path)
			java.directories.add(r3Dir.resolve("src/main/kotlin").path)
			kotlin.directories.add(graffitiCoreDir.resolve("src/main/kotlin").path)
			kotlin.directories.add(r3Dir.resolve("src/main/kotlin").path)
		}
	}
}

dependencies {
	//noinspection UseTomlInstead
	implementation("androidx.browser:browser:1.10.0")
	implementation(libs.androidx.activity)
	implementation(libs.androidx.core.ktx)
	implementation(libs.androidx.lifecycle.runtime.ktx)
	testImplementation(libs.junit)
	androidTestImplementation(libs.androidx.espresso.core)
	androidTestImplementation(libs.androidx.junit)
}

// Generates assets/build-date.txt stamped to the current hour (yyyy-MM-dd:HH).
// Disabled up-to-date caching so hourly rollovers are picked up, while skipping disk writes when unchanged.
abstract class GenerateBuildDateTask : DefaultTask() {
	@get:OutputDirectory
	abstract val outputDir: DirectoryProperty

	@TaskAction
	fun generate() {
		val file = outputDir.get().file("build-date.txt").asFile
		val now = ZonedDateTime.now()
		val formatted = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd:HH"))
		if (!file.exists() || file.readText().trim() != formatted) {
			file.parentFile?.mkdirs()
			file.writeText("$formatted\n")
			println("Updated build-date.txt to: $formatted")
		}
	}
}

// Copies static web UI assets into a dedicated output dir.
// Excludes js/**, tsconfig.json, and build-date.txt so outputs don't overlap with the other asset tasks
// and TypeScript sources / config aren't bundled into the APK.
abstract class CopyStaticWebAssetsTask : DefaultTask() {
	@get:Inject
	abstract val fs: FileSystemOperations

	@get:InputDirectory
	@get:PathSensitive(PathSensitivity.RELATIVE)
	abstract val inputDir: DirectoryProperty

	@get:OutputDirectory
	abstract val outputDir: DirectoryProperty

	@TaskAction
	fun copy() {
		fs.sync {
			from(inputDir) {
				exclude("js/**", "tsconfig.json", "build-date.txt")
			}
			into(outputDir)
		}
	}
}

// Compiles GraffitiCore's TypeScript frontend into this task's output dir (assets/js/) via `npx tsc`.
// Using --outDir keeps the GraffitiCore submodule/override working tree clean and avoids duplicate assets.
abstract class CompileTypescriptTask : DefaultTask() {
	@get:Inject
	abstract val execOps: ExecOperations

	@get:InputFile
	@get:PathSensitive(PathSensitivity.RELATIVE)
	abstract val tsConfigFile: RegularFileProperty

	@get:InputDirectory
	@get:PathSensitive(PathSensitivity.RELATIVE)
	abstract val jsSourceDir: DirectoryProperty

	@get:OutputDirectory
	abstract val outputDir: DirectoryProperty

	@TaskAction
	fun compile() {
		val tsConfig = tsConfigFile.get().asFile
		val jsOut = outputDir.get().dir("js").asFile
		// Clear previous JS output so deleted/renamed .ts files don't leave stale compiled files behind.
		jsOut.deleteRecursively()
		jsOut.mkdirs()
		val npxCmd = if (System.getProperty("os.name").lowercase().contains("windows")) "npx.cmd" else "npx"
		execOps.exec {
			workingDir(tsConfig.parentFile)
			commandLine(npxCmd, "tsc", "-p", tsConfig.absolutePath, "--outDir", jsOut.absolutePath)
		}
	}
}

// Register the three disjoint web-asset tasks via AGP's Variant API.
// AGP 9 disallows passing task Providers to sourceSets.assets.srcDirs; addGeneratedSourceDirectory
// wires task dependencies and build-cache tracking automatically for each variant.
androidComponents {
	onVariants { variant ->
		val capName = variant.name.replaceFirstChar { it.uppercase() }
		val generateBuildDate = tasks.register<GenerateBuildDateTask>("generate${capName}BuildDate") {
			outputs.upToDateWhen { false }
		}
		val copyStaticWebAssets = tasks.register<CopyStaticWebAssetsTask>("copy${capName}StaticWebAssets") {
			inputDir.set(webAssetsDir)
		}
		val compileTypescript = tasks.register<CompileTypescriptTask>("compile${capName}Typescript") {
			tsConfigFile.set(webAssetsDir.resolve("tsconfig.json"))
			jsSourceDir.set(webAssetsDir.resolve("js"))
		}
		variant.sources.assets?.addGeneratedSourceDirectory(generateBuildDate, GenerateBuildDateTask::outputDir)
		variant.sources.assets?.addGeneratedSourceDirectory(copyStaticWebAssets, CopyStaticWebAssetsTask::outputDir)
		variant.sources.assets?.addGeneratedSourceDirectory(compileTypescript, CompileTypescriptTask::outputDir)
	}
}
