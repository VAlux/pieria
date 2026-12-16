plugins {
	java
	id("io.spring.dependency-management")
	id("org.graalvm.buildtools.native")
}

dependencyManagement {
	imports {
		// Pin Jackson (databind + toml dataformat) via the same BOM the other modules use.
		mavenBom("org.springframework.boot:spring-boot-dependencies:4.0.6")
		mavenBom("org.springframework.ai:spring-ai-bom:${property("springAiVersion")}")
	}
}

val picocliVersion = "4.7.6"

dependencies {
	implementation(project(":shared"))
	implementation(project(":gateway"))
	implementation("info.picocli:picocli:$picocliVersion")
	// Generates META-INF/native-image reflect-config for the @Command tree at compile time.
	annotationProcessor("info.picocli:picocli-codegen:$picocliVersion")
	// Jackson databind + TOML come transitively from :shared (api).

	testImplementation("org.junit.jupiter:junit-jupiter")
	testImplementation("org.assertj:assertj-core")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Tell picocli-codegen which command the project roots at (used for the generated native config).
tasks.compileJava {
	options.compilerArgs.add("-Aproject=dev.alvo.pieria.cli")
}

tasks.test {
	// CLI tests must never reach a real daemon. This repo dogfoods Pieria, so a developer
	// machine usually HAS one live on the default port — without this pin, tests asserting
	// fail-closed "daemon unavailable" behavior pass in CI and fail locally. Tests that DO
	// want a daemon point at a StubDaemon through an explicit URL, so this only affects the
	// env-var fallback in DaemonUrls.resolve.
	environment("PIERIA_DAEMON_URL", "http://127.0.0.1:1")
	// Commands that drive Docker run against a fake `docker` (testsupport.FakeDocker writes it) placed
	// first on the PATH, so tests exercise the real subprocess path without a production switch.
	val fakeDocker = layout.buildDirectory.dir("fake-docker").get().asFile
	environment("FAKE_DOCKER_DIR", fakeDocker.absolutePath)
	environment("PATH", fakeDocker.resolve("bin").absolutePath + File.pathSeparator + System.getenv("PATH"))
	// Blank counts as unset, so a developer's own PIERIA_HOME never leaks in: the CLI's install root then
	// comes from user.home, which each stack test points at a temporary directory.
	environment("PIERIA_HOME", "")
}

// --- Embed harness command templates as classpath resources ---
// The native release ships only bin/, so the slash-command templates are not on disk afterwards. We
// embed them from the repo's harness/ tree into the CLI binary; `pieria harness install` writes them
// into each harness's command directory, substituting <PIERIA_BIN>. Lifecycle hooks need no assets:
// they invoke `pieria hook ...` directly.
val stageHarnessAssets by tasks.registering(Sync::class) {
	description = "Stage harness command templates as embeddable classpath resources (harness/...)."
	into(layout.buildDirectory.dir("generated/harness-resources"))
	// Nest under harness/ so the classpath resource paths are harness/claude-code/commands/*.md, etc.
	from(rootProject.layout.projectDirectory.dir("harness")) {
		into("harness")
		include(
			"claude-code/commands/*.md", "codex/commands/*.md", "opencode/commands/*.md"
		)
	}
}

sourceSets["main"].resources.srcDir(stageHarnessAssets)

// --- Embed the build version as a classpath resource ---
// BuildInfo.current() (and `pieria --version`) read /version.txt; the dist tasks copy the same stamp
// next to the binaries for version reporting.
val stageVersion by tasks.registering {
	description = "Write the project version to a classpath resource (version.txt)."
	val outDir = layout.buildDirectory.dir("generated/version")
	val projectVersion = project.version.toString()
	inputs.property("version", projectVersion)
	outputs.dir(outDir)
	doLast {
		outDir.get().file("version.txt").asFile.apply {
			parentFile.mkdirs()
			writeText(projectVersion)
		}
	}
}

sourceSets["main"].resources.srcDir(stageVersion)

// --- Embed the release-pinned Compose file ---
// `pieria setup` writes this file into the directory the CLI manages, so the CLI and the images it
// starts are always the same release. A release build (-PpieriaVersion=<tag>) pins that tag; any
// other build pins `dev`, the tag packaging/docker/build.compose.yaml gives locally built images.
val stageCompose by tasks.registering(Sync::class) {
	description = "Stage compose.yaml, pinned to the release tag, as a classpath resource (compose/compose.yaml)."
	val imageTag = providers.gradleProperty("pieriaVersion").map { it.trim() }.filter { it.isNotEmpty() }.orElse("dev")
	inputs.property("imageTag", imageTag)
	into(layout.buildDirectory.dir("generated/compose-resources"))
	from(rootProject.layout.projectDirectory.file("compose.yaml")) {
		into("compose")
		filter { line -> line.replace("\${PIERIA_VERSION:-dev}", imageTag.get()) }
	}
}

sourceSets["main"].resources.srcDir(stageCompose)

graalvmNative {
	binaries {
		named("main") {
			imageName.set("pieria")
			mainClass.set("dev.alvo.pieria.cli.PieriaCli")
			buildArgs.addAll(
				"-H:+ReportExceptionStackTraces",
				// Auto-register api.request/response DTOs for reflection (see :shared ApiContractFeature).
				// Replaces the hand-maintained api.* entries that used to live in reflect-config.json.
				"--features=dev.alvo.pieria.api.ApiContractFeature,dev.alvo.pieria.mcp.McpNativeFeature"
			)
		}
	}
}

// Copy the CLI into an existing install without clearing its other files.
val deployLocal by tasks.registering(Copy::class) {
	group = "distribution"
	description = "Native-compile only the CLI and copy the pieria binary into ~/.local/share/pieria/bin."
	dependsOn("cliDist")
	from(layout.buildDirectory.dir("distributions/pieria-cli")) {
		include("bin/pieria", "bin/pieria.exe", "bin/version.txt")
	}
	val home = providers.environmentVariable("PIERIA_HOME").orElse(
		providers.systemProperty("user.home").map { "$it/.local/share/pieria" }
	)
	into(home)
	// Replacing the installed binary invalidates AMFI's signature cache for that path, so macOS SIGKILLs
	// the next exec (`Killed: 9`). Re-sign the fresh `pieria` ad-hoc so it launches without a manual
	// codesign step.
	doLast {
		if (providers.systemProperty("os.name").orElse("").get().lowercase().contains("mac")) {
			val bin = destinationDir.resolve("bin/pieria")
			if (bin.isFile) {
				val proc = ProcessBuilder("codesign", "--force", "--sign", "-", bin.absolutePath)
					.redirectErrorStream(true)
					.start()
				val output = proc.inputStream.bufferedReader().readText()
				if (proc.waitFor() != 0) {
					throw GradleException("codesign failed for ${bin.name}: $output")
				}
				logger.lifecycle("pieria: re-signed ${bin.name} ad-hoc (macOS AMFI)")
			}
		}
	}
}

// Local and release archives use the same CLI-only layout.
val cliDist by tasks.registering(Sync::class) {
	group = "distribution"
	description = "Stage the native Pieria CLI and its version stamp."
	into(layout.buildDirectory.dir("distributions/pieria-cli"))
	from(tasks.named("nativeCompile")) {
		into("bin")
		include("pieria", "pieria.exe")
	}
	from(stageVersion) {
		into("bin")
	}
}
