###### FIRST STAGE ######
FROM --platform=$BUILDPLATFORM oven/bun:1.3.14-alpine AS build

WORKDIR /app

COPY ./bun.lockb ./bun.lockb
COPY ./package.json ./package.json
COPY ./patches ./patches

RUN bun install --frozen-lockfile

ENV NODE_ENV="production"

COPY ./assets ./assets
COPY ./components ./components
COPY ./composables ./composables
COPY ./dto ./dto
COPY ./layouts ./layouts
COPY ./locales ./locales
COPY ./modules ./modules
COPY ./pages ./pages
COPY ./plugins ./plugins
COPY ./public ./public
COPY ./server ./server
COPY ./stores ./stores
COPY ./utils ./utils
COPY ./nuxt.config.ts ./nuxt.config.ts

RUN bun run build

###### SECOND STAGE ######
FROM --platform=$BUILDPLATFORM node:24-alpine AS runtime
LABEL org.opencontainers.image.source="https://github.com/DBRepo-Project/dbrepo"

RUN apk add --no-cache curl bash

USER 1000

WORKDIR /app

# Set the mode while copying; a separate chmod would duplicate the whole .output layer.
COPY --from=build --chown=1000 --chmod=755 /app/.output /app/.output

# Declare per-build args last: COMMIT changes on every CI build and would otherwise
# invalidate every RUN after its declaration.
ARG APP_VERSION="latest"
ARG COMMIT=""

ENV NUXT_PUBLIC_VERSION="${APP_VERSION:-}"
ENV NUXT_PUBLIC_COMMIT="${COMMIT:-}"

EXPOSE 3000

ENTRYPOINT [ "node", ".output/server/index.mjs" ]
