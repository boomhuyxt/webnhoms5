# Stage 1: Build WAR artifact with Maven
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app

COPY pom.xml .
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn clean package -DskipTests -B

# Stage 2: Runtime with Payara Micro (Jakarta EE 11)
FROM payara/micro:7.2026.12

USER root
RUN mkdir -p /app/shared_data && chown -R payara:payara /app/shared_data
USER payara

COPY --from=build --chown=payara:payara /app/target/*.war /opt/payara/deployments/app.war

EXPOSE 3060 9999
CMD ["--port", "3060", "--deploy", "/opt/payara/deployments/app.war", "--contextroot", "/"]
