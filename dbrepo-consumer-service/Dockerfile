###### FIRST STAGE ######
# Keep the Boot classpath order verified by the packaged logging smoke test.
FROM --platform=$BUILDPLATFORM maven:3.9.9-amazoncorretto-21 AS build
LABEL org.opencontainers.image.authors="martin.weise@tuwien.ac.at"

# Resolve dependencies from the POMs and the local dbrepo-core repository in lib/
# before copying sources, so source edits reuse the cached dependency layer.
COPY ./pom.xml ./pom.xml
COPY ./amqp-service/pom.xml ./amqp-service/pom.xml
COPY ./report/pom.xml ./report/pom.xml
COPY ./repositories/pom.xml ./repositories/pom.xml
COPY ./services/pom.xml ./services/pom.xml
COPY ./lib ./lib

RUN mvn -fn dependency:go-offline

COPY ./amqp-service ./amqp-service
COPY ./report ./report
COPY ./repositories ./repositories
COPY ./services ./services

# Make sure it compiles
RUN mvn -q clean package -DskipTests

###### SECOND STAGE ######
FROM --platform=$BUILDPLATFORM docker.io/bitnamilegacy/java:21 AS runtime
LABEL org.opencontainers.image.authors="martin.weise@tuwien.ac.at"
LABEL org.opencontainers.image.source="https://github.com/DBRepo-Project/dbrepo"

RUN mkdir -p /var/log/app/service/consumer && \
    chown -R 1001:1001 /var/log/app/service/consumer

WORKDIR /app

RUN useradd dbrepo --uid 1001 && \
    chown -R 1001:1001 /app

USER 1001

COPY --from=build --chown=1001 ./amqp-service/target/*service-*.jar ./consumer-service.jar

ENV JAVA_OPTS=""

ENTRYPOINT exec java $JAVA_OPTS -jar ./consumer-service.jar
