FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml taikhoan.sql ./
COPY src/main ./src/main
COPY web ./web
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -Daether.connector.requestTimeout=30000 -Dmaven.test.skip=true package

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /app/target/lib ./lib
COPY --from=build /app/target/cinevault-transfer-1.0.jar ./cinevault.jar
ENV TZ=Asia/Ho_Chi_Minh
ENTRYPOINT ["java", "-Dfile.encoding=UTF-8", "-Djava.awt.headless=true", "-cp", "cinevault.jar:lib/*"]
CMD ["com.cinevault.web.MainWebServer"]
