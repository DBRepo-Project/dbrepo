###### FIRST STAGE ######
FROM --platform=$BUILDPLATFORM maven:3-amazoncorretto-21 AS build
LABEL org.opencontainers.image.authors="martin.weise@tuwien.ac.at"

# Resolve dependencies from the POMs and the local dbrepo-core repository in lib/
# before copying sources, so source edits reuse the cached dependency layer.
COPY ./pom.xml ./pom.xml
COPY ./oai/pom.xml ./oai/pom.xml
COPY ./report/pom.xml ./report/pom.xml
COPY ./repositories/pom.xml ./repositories/pom.xml
COPY ./rest-service/pom.xml ./rest-service/pom.xml
COPY ./services/pom.xml ./services/pom.xml
COPY ./lib ./lib

RUN mvn -fn dependency:go-offline

COPY ./oai ./oai
COPY ./report ./report
COPY ./repositories ./repositories
COPY ./rest-service ./rest-service
COPY ./services ./services

# Make sure it compiles
RUN mvn -q clean package -DskipTests

###### SECOND STAGE ######
FROM --platform=$BUILDPLATFORM docker.io/bitnamilegacy/java:21 AS runtime
LABEL org.opencontainers.image.authors="martin.weise@tuwien.ac.at"
LABEL org.opencontainers.image.source="https://github.com/DBRepo-Project/dbrepo"

RUN apt-get update && \
    apt-get install -y \
    curl \
    jq && \
    apt-get clean

WORKDIR /app

RUN mkdir -p /var/log/app/service/metadata && \
    chown -R 1001:1001 /var/log/app

RUN adduser dbrepo --uid 1001 && \
    chown -R 1001:1001 /app

USER 1001

COPY --from=build --chown=1001 ./rest-service/target/*service*.jar ./metadata-service.jar

# non-root port
EXPOSE 8080

ENV JAVA_OPTS=""

ENTRYPOINT exec java $JAVA_OPTS -jar ./metadata-service.jar
