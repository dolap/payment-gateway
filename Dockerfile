# Build stage: compile the jar with the project's own Gradle wrapper (no tests; CI runs those).
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
RUN chmod +x gradlew && ./gradlew --no-daemon dependencies > /dev/null 2>&1 || true
COPY src src
RUN ./gradlew --no-daemon bootJar -x test

# Run stage: JRE only, non-root.
FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 app
USER app
COPY --from=build /src/build/libs/*.jar /app.jar
EXPOSE 8080
# Healthy once the readiness probe is UP (application started, database reachable). The long start period
# covers a slow first start; failures during it do not count.
HEALTHCHECK --interval=10s --timeout=3s --start-period=90s --retries=5 \
  CMD curl -fsS http://localhost:8080/actuator/health/readiness || exit 1
ENTRYPOINT ["java", "-jar", "/app.jar"]
