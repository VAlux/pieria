plugins {
	`java-library`
	id("io.spring.dependency-management")
}

dependencyManagement {
	imports {
		mavenBom("org.springframework.boot:spring-boot-dependencies:4.0.6")
		mavenBom("org.springframework.ai:spring-ai-bom:${property("springAiVersion")}")
	}
}

dependencies {
	api(project(":shared"))

	// Apache Tika for PDF text extraction (pulls PDFBox transitively). We depend on the scoped
	// tika-parser-pdf-module rather than tika-parsers-standard-package: the standard package drags in
	// the mail module, whose transitive org.eclipse.angus:angus-activation ships a native-image Feature
	// (AngusActivationFeature) that aborts the GraalVM build with NoClassDefFoundError:
	// jakarta/mail/MessagingException (no jakarta.mail on the classpath). The pdf module is all the PDF
	// path needs; PdfReader drives PDFParser directly (no AutoDetectParser, no ServiceLoader).
	implementation("org.apache.tika:tika-core:3.3.1")
	implementation("org.apache.tika:tika-parser-pdf-module:3.3.1") {
		// jaxb-runtime (used for PDF XMP metadata) drags in org.eclipse.angus:angus-activation, whose
		// native-image Feature (AngusActivationFeature) aborts the GraalVM build:
		// NoClassDefFoundError: jakarta/mail/MessagingException. Its default mailcap registers mail
		// DataContentHandlers reflectively, which need jakarta.mail — absent here, and not needed:
		// XMP is unmarshalled straight to beans and never touches the activation DataHandler path.
		// Drop the activation impl; jakarta.activation-api (below) stays for JAXB's link-time refs.
		exclude(group = "org.eclipse.angus", module = "angus-activation")
		// --- Native-image size trim (see .github/workflows/release.yml) ---
		// The macOS release runner gives native-image only ~5.7GB, and the daemon image reached
		// 49,850 types / 256,123 reachable methods — enough that "Compiling methods" spent 87% of
		// its time in GC and then died with OutOfMemoryError. These two subtrees are the largest
		// dead weight the PDF parser drags in, and PdfReader uses neither:
		//
		// pdfbox-tools is PDFBox's command-line/PDFDebugger bundle; its only hook into the parse
		// path is ImageIOUtil on the page-rendering branch, which PdfReader disables outright
		// (IMAGE_STRATEGY.NONE + NO_OCR). Excluding it also keeps Swing/AWT out of the image.
		exclude(group = "org.apache.pdfbox", module = "pdfbox-tools")
		// BouncyCastle is ~5k crypto classes used only to decrypt password-protected PDFs and to
		// verify embedded signatures. Documents are read locally and unencrypted; an encrypted
		// PDF is refused by PdfReader as unreadable (a people-readable
		// message), rather than costing every build the whole provider.
		exclude(group = "org.bouncycastle", module = "bcjmail-jdk18on")
		exclude(group = "org.bouncycastle", module = "bcprov-jdk18on")
	}
	constraints {
		// Tika 3.3.1 pins PDFBox 3.0.7, whose PDDocument.<clinit> eagerly reaches AWT. PDFBox
		// 3.0.8 removes that warm-up (PDFBOX-6214), allowing PDDocument and the logging backend to
		// retain their normal runtime initialization in a macOS native image. Keep all PDFBox 3.x
		// modules aligned, and remove these constraints once a Tika upgrade supplies 3.0.8 or later.
		implementation("org.apache.pdfbox:fontbox:3.0.8")
		implementation("org.apache.pdfbox:pdfbox:3.0.8")
		implementation("org.apache.pdfbox:pdfbox-io:3.0.8")
		implementation("org.apache.pdfbox:xmpbox:3.0.8")
	}
	// JAXB links against the activation API; keep it even though the angus impl is excluded above.
	implementation("jakarta.activation:jakarta.activation-api:2.1.4")

	testImplementation("org.junit.jupiter:junit-jupiter")
	testImplementation("org.assertj:assertj-core")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
