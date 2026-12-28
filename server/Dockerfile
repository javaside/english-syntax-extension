FROM eclipse-temurin:21-jre-alpine
WORKDIR /opt/syntax
COPY build/libs/syntax-server.jar app.jar
USER 10001:10001
ENTRYPOINT ["java","-XX:MaxRAMPercentage=55","-jar","app.jar"]
