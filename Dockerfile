# One image per service: docker build --build-arg SERVICE=sales .
FROM eclipse-temurin:25-jdk AS build
WORKDIR /app
COPY . .
ARG SERVICE
RUN ./mvnw -q -pl ${SERVICE} -am package -DskipTests && cp ${SERVICE}/target/${SERVICE}-*.jar app.jar

FROM eclipse-temurin:25-jre
RUN groupadd --system --gid 10001 app \
 && useradd --system --uid 10001 --gid app --home-dir /app --shell /usr/sbin/nologin app \
 && install -d -o app -g app -m 0755 /app \
 && install -d -o app -g app -m 0700 /var/lib/identity/keys /var/lib/waiting-room/keys
WORKDIR /app
COPY --from=build --chown=app:app /app/app.jar app.jar
USER app
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
