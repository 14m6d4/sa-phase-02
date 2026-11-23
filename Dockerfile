# One image per service: docker build --build-arg SERVICE=sales .
FROM eclipse-temurin:25-jdk AS build
WORKDIR /app
COPY . .
ARG SERVICE
RUN ./mvnw -q -pl ${SERVICE} -am package -DskipTests && cp ${SERVICE}/target/${SERVICE}-*.jar app.jar

FROM eclipse-temurin:25-jre
WORKDIR /app
COPY --from=build /app/app.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
