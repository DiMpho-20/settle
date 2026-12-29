# Build from the repository root: docker build -f participant-simulator/Dockerfile .
FROM eclipse-temurin:25-jdk AS build
WORKDIR /workspace
COPY .mvn .mvn
COPY mvnw pom.xml ./
COPY settle-messages/pom.xml settle-messages/pom.xml
COPY settle-core/pom.xml settle-core/pom.xml
COPY participant-simulator/pom.xml participant-simulator/pom.xml
RUN ./mvnw -B -pl participant-simulator -am dependency:go-offline -DexcludeGroupIds=dev.settle
COPY settle-messages/src settle-messages/src
COPY participant-simulator/src participant-simulator/src
RUN ./mvnw -B -pl participant-simulator -am package -DskipTests

FROM eclipse-temurin:25-jre
# The base image is rebuilt less often than Ubuntu publishes fixes. Build with --pull --no-cache to get them all.
RUN apt-get update && apt-get upgrade -y && rm -rf /var/lib/apt/lists/*
RUN useradd --system --uid 10001 sim && mkdir /data && chown sim /data
USER sim
WORKDIR /app
COPY --from=build /workspace/participant-simulator/target/participant-simulator-*-exec.jar app.jar
EXPOSE 8090
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
