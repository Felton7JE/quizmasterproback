# Build stage
FROM maven:3.9.6-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn clean package -DskipTests

# Runtime stage
FROM eclipse-temurin:17-jre-jammy
WORKDIR /app

# Otimizações de memória para planos gratuitos de 512MB RAM (SerialGC economiza ~100MB de overhead)
ENV JAVA_TOOL_OPTIONS="-XX:+UseSerialGC -Xss256k -XX:MaxRAMPercentage=70.0 -Dfile.encoding=UTF-8"

COPY --from=build /app/target/*.jar app.jar

# Render e outros serviços usam a variável PORT automaticamente
EXPOSE 8080 10000 7860

ENTRYPOINT ["java", "-jar", "app.jar"]
