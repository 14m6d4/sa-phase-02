# One image per service: docker build --build-arg SERVICE=sales .
FROM eclipse-temurin:25-jdk AS build
WORKDIR /app
COPY . .
# Every module in one stage with no SERVICE in sight: the service images share it, so BuildKit
# builds it once per compose build; the cache mount keeps Maven's downloads between builds.
RUN --mount=type=cache,target=/root/.m2 ./mvnw -q package -DskipTests

FROM eclipse-temurin:25-jre
RUN groupadd --system --gid 10001 app \
 && useradd --system --uid 10001 --gid app --home-dir /app --shell /usr/sbin/nologin app \
 && install -d -o app -g app -m 0755 /app \
 && install -d -o app -g app -m 0700 /var/lib/identity/keys /var/lib/waiting-room/keys
WORKDIR /app
ARG SERVICE
COPY --from=build --chown=app:app /app/${SERVICE}/target/${SERVICE}-*.jar app.jar
USER app
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
