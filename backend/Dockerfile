FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY backend/pom.xml .
RUN mvn -B -q dependency:go-offline
COPY backend/src ./src
RUN mvn -B -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/target/*.jar /tmp/
RUN set -eux; \
    JAR=$(ls /tmp/*.jar | grep -v '/original-' | head -n 1); \
    test -n "$JAR"; \
    mv "$JAR" /app/app.jar; \
    rm -f /tmp/*.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
