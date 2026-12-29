plugins {
	java
	id("org.springframework.boot") version "4.1.1"
	id("io.spring.dependency-management") version "1.1.7"
	id("org.graalvm.buildtools.native") version "1.1.8" // nativeCompile. Spring Boot 4.1.1이 관리하는 버전
	id("org.hibernate.orm") version "7.4.5.Final" // Spring Boot가 쓰는 Hibernate와 같은 버전으로 맞춘다
}

group = "com.example"
version = "0.0.1-SNAPSHOT"

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(21)
	}
}

repositories {
	mavenCentral()
}

dependencies {
	implementation("org.springframework.boot:spring-boot-starter-actuator")
	runtimeOnly("io.micrometer:micrometer-registry-prometheus") // /actuator/prometheus
	implementation("org.springframework.boot:spring-boot-starter-data-jpa")
	implementation("org.springframework.boot:spring-boot-starter-data-redis")
	implementation("org.springframework.boot:spring-boot-starter-kafka")
	implementation("org.springframework.boot:spring-boot-starter-flyway")
	implementation("org.springframework.boot:spring-boot-starter-security")
	implementation("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server")
	implementation("org.springframework.boot:spring-boot-starter-restclient")
	implementation("org.springframework.boot:spring-boot-starter-validation")
	implementation("org.springframework.boot:spring-boot-starter-webmvc")
	implementation("org.flywaydb:flyway-database-postgresql")
	implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.1.1")
	implementation("org.postgresql:postgresql") // 중복 예매 충돌을 PostgreSQL 제약조건 이름으로 구분
	testImplementation("org.springframework.boot:spring-boot-starter-actuator-test")
	testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
	testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
	testImplementation("org.springframework.boot:spring-boot-starter-security-test")
	testImplementation("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server-test")
	testImplementation("org.springframework.boot:spring-boot-starter-validation-test")
	testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
	useJUnitPlatform()
}

// 네이티브 이미지에서는 실행 중에 프록시 클래스를 만들 수 없다.
// 지연 로딩(@ManyToOne LAZY)이 동작하도록 빌드할 때 엔티티 바이트코드에 미리 넣어 둔다.
hibernate {
	enhancement {
	}
}

// 네이티브 이미지: GraalVM 25가 있는 곳에서 ./gradlew nativeCompile (GitHub Actions의 native.yml이 대신 해 준다)
graalvmNative {
	testSupport = false // 테스트는 JVM에서만 돌린다
	binaries.named("main") {
		imageName = "ticketing"
		buildArgs.add("-H:+AddAllCharsets") // 한글 Windows 콘솔(MS949)에서도 로그가 깨지지 않게
	}
}
