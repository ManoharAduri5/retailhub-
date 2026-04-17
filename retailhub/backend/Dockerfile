# ─── Dockerfile (same pattern for all 4 microservices + gateway) ──────────────
#
# Multi-stage build:
# Stage 1 (builder): Maven builds the JAR
# Stage 2 (runtime): Only the JRE + JAR — no build tools, smaller & safer image
#
# WHY multi-stage?
# The Maven image is ~500MB. We don't ship that to prod.
# The eclipse-temurin:17-jre-alpine image is ~80MB.
# Smaller image = faster pull, smaller attack surface, lower ACR storage cost.

FROM maven:3.9-eclipse-temurin-17 AS builder
WORKDIR /app
COPY pom.xml .
# Download dependencies first (cached layer — only re-downloads when pom.xml changes)
RUN mvn dependency:go-offline -q
COPY src ./src
RUN mvn clean package -DskipTests -q

FROM eclipse-temurin:17-jre-alpine AS runtime
WORKDIR /app

# Non-root user for security — never run Java apps as root in prod
RUN addgroup -S retailhub && adduser -S retailhub -G retailhub
USER retailhub

COPY --from=builder /app/target/*.jar app.jar

# Expose the port this service runs on (override per service)
EXPOSE 8081

# JVM tuning for containers:
# -XX:+UseContainerSupport     → JVM respects K8s memory limits (not host RAM)
# -XX:MaxRAMPercentage=75.0    → Use 75% of container memory for heap
# -Djava.security.egd=...      → Faster startup (avoid /dev/random blocking)
ENTRYPOINT ["java", \
  "-XX:+UseContainerSupport", \
  "-XX:MaxRAMPercentage=75.0", \
  "-Djava.security.egd=file:/dev/./urandom", \
  "-jar", "app.jar"]
