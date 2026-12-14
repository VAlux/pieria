plugins {
	java
	id("io.spring.dependency-management")
}

dependencyManagement {
	imports {
		mavenBom("org.springframework.boot:spring-boot-dependencies:4.0.6")
		mavenBom("org.springframework.ai:spring-ai-bom:${property("springAiVersion")}")
	}
}

dependencies {
	implementation(project(":shared"))
	implementation("org.springframework.ai:spring-ai-mcp")
	implementation("io.modelcontextprotocol.sdk:mcp")
	compileOnly("org.graalvm.sdk:nativeimage:25.0.3")

	testImplementation("org.springframework.boot:spring-boot-starter-test")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Spring AI uses Java parameter names as the MCP schema and argument keys.
tasks.compileJava {
	options.compilerArgs.add("-parameters")
}
