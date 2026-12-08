# --- Build stage: compile the app with Maven ---
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -B -ntp dependency:go-offline
COPY src ./src
RUN mvn -B -ntp package -DskipTests

# --- Runtime stage: small JRE image, non-root user ---
FROM eclipse-temurin:21-jre
WORKDIR /app
RUN groupadd --system app && useradd --system --gid app --uid 1001 app \
    && mkdir -p /data && chown app:app /data
COPY --from=build /src/target/camunda8-order-demo-*.jar /app/app.jar
USER app
ENV ORDERS_DB_URL=jdbc:h2:file:/data/orders
VOLUME /data
EXPOSE 8081
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
