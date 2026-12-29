FROM eclipse-temurin:21-jdk-jammy AS source
WORKDIR /workspace
COPY gradlew build.gradle.kts settings.gradle.kts ./
COPY gradle/wrapper/ gradle/wrapper/
RUN sh gradlew --version
COPY src/main/ src/main/

FROM source AS tests
COPY src/test/ src/test/
CMD ["sh", "gradlew", "--no-daemon", "--console=plain", "test"]

FROM source AS package
RUN sh gradlew --no-daemon bootJar && cp build/libs/ticketing-*.jar /app.jar

FROM eclipse-temurin:21-jre-jammy AS runtime
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* && useradd --system --create-home ticketing
WORKDIR /app
COPY --from=package /app.jar app.jar
USER ticketing
EXPOSE 8090
ENTRYPOINT ["java", "-jar", "app.jar"]
