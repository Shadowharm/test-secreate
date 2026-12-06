FROM maven:3.9.14-eclipse-temurin-21 AS build

WORKDIR /build
COPY pom.xml ./
COPY src/main ./src/main
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp package -DskipTests

FROM eclipse-temurin:21-jre-jammy@sha256:a1f290685211bdddc1bae17d9de360807e6e2c21db84111d9420416786905e9c

WORKDIR /app
COPY --from=build /build/target/secreate-app.jar app.jar

USER 10001
ENTRYPOINT ["java", "-jar", "app.jar"]
