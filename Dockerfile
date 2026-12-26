# Stage 1: Build WAR artifact & compiled classes with Maven
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app

COPY pom.xml .
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn clean package -DskipTests -B

# Stage 2: Standalone Java RMI Server runtime (Module 6)
FROM eclipse-temurin:17-jre AS rmi
WORKDIR /app

COPY --from=build /app/target/classes ./classes
RUN mkdir -p /app/shared_data

ENV RMI_PORT=1099
ENV RMI_NODE_NAME=RMI-Master-Node
EXPOSE 1099
ENTRYPOINT ["java", "-cp", "/app/classes", "com.cinevault.net.RmiCopyrightServer"]

# Stage 3 (default): Web Dashboard + TCP Key Log + TCP Control + Multicast runtime (Payara Micro)
FROM payara/micro:7.2026.12 AS web

USER root
RUN mkdir -p /app/shared_data && chown -R payara:payara /app/shared_data
USER payara

COPY --from=build --chown=payara:payara /app/target/*.war /opt/payara/deployments/app.war

EXPOSE 3060 9999 9095 4446/udp
CMD ["--port", "3060", "--deploy", "/opt/payara/deployments/app.war", "--contextroot", "/"]
