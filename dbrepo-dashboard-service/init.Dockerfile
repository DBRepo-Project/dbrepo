FROM --platform=$BUILDPLATFORM python:3.11-alpine3.23
LABEL org.opencontainers.image.authors="martin.weise@tuwien.ac.at"
LABEL org.opencontainers.image.source="https://github.com/DBRepo-Project/dbrepo"

RUN apk add --no-cache \
    curl \
    bash \
    jq

RUN adduser -D dbrepo --uid 1001 && \
    mkdir -p /var/log/app/service/dashboard && \
    chown -R 1001:1001 /var/log/app

# gunicorn is already in Pipfile.lock. A separate `pipenv install gunicorn` would also
# install every package a second time, into a virtualenv that is never used.
COPY dbrepo-dashboard-service/Pipfile dbrepo-dashboard-service/Pipfile.lock ./

COPY dbrepo-dashboard-service/lib ./lib

RUN --mount=type=cache,target=/root/.cache \
    pip install pipenv && \
    pipenv install --system --deploy

WORKDIR /app

USER 1001

COPY --chown=1001 dbrepo-dashboard-service/init.py dbrepo-dashboard-service/provision.py ./
COPY --chown=1001 dbrepo-dashboard-ui/dashboards/System ./system-dashboards

ENTRYPOINT [ "python", "./init.py" ]
