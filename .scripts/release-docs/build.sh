#!/usr/bin/env bash
# Run in a disposable checkout of the release, with tooling from the workflow revision.
set -euo pipefail
export DOC_VERSION="${1#v}"
[[ $DOC_VERSION =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
test "$(make version)" = "$DOC_VERSION"
CLIENT_VERSION=$(python -c 'import tomllib; print(tomllib.load(open("lib/python/pyproject.toml","rb"))["project"]["version"])')
CHART_VERSION=$(python -c 'import yaml; print(yaml.safe_load(open("helm/dbrepo/Chart.yaml"))["version"])')
[[ $CLIENT_VERSION =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
[[ $CHART_VERSION =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
export CLIENT_VERSION
tools=.scripts/release-docs
out=$(mkdir -p "$2" && cd "$2" && pwd)
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

mvn -B -q -f lib/java/dbrepo-core/pom.xml clean install -DskipTests
bash "$tools/export.sh" "$tmp"
python "$tools/reference.py" "$DOC_VERSION" "$tmp" "$out"
openapi-spec-validator "$out/openapi.yaml"

cp "$tools/sphinx_conf.py" "$tmp/conf.py"
cp -R lib/python/docs/guide "$tmp/guide"
cat > "$tmp/index.rst" <<EOF
DBRepo Python client $CLIENT_VERSION
============================================

For DBRepo $DOC_VERSION, install with \`\`pip install dbrepo==$CLIENT_VERSION\`\`.
See the \`quickstart <../user-guide/quickstart/>\`_ for a first query.

.. toctree::
   :maxdepth: 2

   guide/rest-client
   guide/amqp-client
EOF
PYTHONPATH="$PWD/lib/python" sphinx-build -q -W -E -b html -d "$tmp/cache" "$tmp" "$tmp/html"
grep -q 'add_database_replica' "$tmp/html/guide/rest-client.html"
printf '{"app":"%s","python":"%s","chart":"%s"}\n' \
    "$DOC_VERSION" "$CLIENT_VERSION" "$CHART_VERSION" > "$tmp/html/release-versions.json"
tar -czf "$out/python-sphinx.tar.gz" -C "$tmp/html" .
grep -Fq "## [v$DOC_VERSION]" docs/dev/changelog.md
(cd docs && tar -czf "$out/guides.tar.gz" admin-guide developer-guide dev/changelog.md \
    dev/replication-*.md maintainer-guide/purge-archived-table.md)
