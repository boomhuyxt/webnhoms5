# Stage 1: Build WAR artifact with Maven
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app

COPY pom.xml .
RUN mvn dependency:go-offline -B

COPY src ./src
RUN mvn clean package -DskipTests -B

# Stage 2: Runtime with Payara Micro (Jakarta EE 11)
FROM payara/micro:7.2026.12

COPY --from=build --chown=payara:payara /app/target/*.war /opt/payara/deployments/app.war

EXPOSE 8080
CMD ["--deploy", "/opt/payara/deployments/app.war", "--contextroot", "/"]
