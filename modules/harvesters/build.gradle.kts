plugins {
	java
	id("io.spring.dependency-management")
	id("org.springframework.boot")
}

dependencyManagement {
	imports {
		mavenBom("org.springframework.boot:spring-boot-dependencies:4.0.6")
	}
}

dependencies {
	implementation(project(":harvester-sdk"))
	implementation(project(":shared"))

	testImplementation("org.junit.jupiter:junit-jupiter")
	testImplementation("org.assertj:assertj-core")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.bootJar {
	archiveFileName.set("pieria-harvest.jar")
	mainClass.set("dev.alvo.pieria.harvesters.PieriaHarvest")
}
