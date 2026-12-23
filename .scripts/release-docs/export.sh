#!/usr/bin/env bash
set -euo pipefail
out=$(cd "$1" && pwd)
export REPLICATION_OUTBOX_PATH="$out/outbox.json" REPLICATION_OUTBOX_ENABLED=false
export LOGGING_FILE_NAME="$out/application.log" SPARK_LOCAL_IP=127.0.0.1
for service in data metadata replication; do
  root="dbrepo-$service-service"
  target="$root/rest-service/src/test/java/at/ac/tuwien/ifs/dbrepo/ExportOpenApiTest.java"
  test ! -e "$target"
  trap 'rm -f "$target"' EXIT
  cp .scripts/release-docs/ExportOpenApiTest.java "$target"
  DBREPO_SCHEMA_OUT="$out/$service.json" mvn -B -q clean -f "$root/pom.xml" \
    -Dtest=ExportOpenApiTest -Dsurefire.failIfNoSpecifiedTests=false test
  rm "$target"
  trap - EXIT
  test -s "$out/$service.json"
done
