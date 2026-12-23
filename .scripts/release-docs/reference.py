"""Build one OpenAPI document from Spring MVC and the Flask route descriptions."""
import ast
import json
import re
import sys
from pathlib import Path

import yaml


def flask_schema(service):
    root = Path(f"dbrepo-{service}-service")
    module = ast.parse((root / "app.py").read_text())
    template = next(n.value for n in module.body if isinstance(n, ast.Assign)
                    and ast.unparse(n.targets[0]) == "template")
    components = next(ast.literal_eval(v) for k, v in zip(template.keys, template.values)
                      if k.value == "components")
    paths = {}
    for fn in module.body:
        if not isinstance(fn, ast.FunctionDef):
            continue
        calls = [d for d in fn.decorator_list if isinstance(d, ast.Call)]
        specs = [d.args[0].value for d in calls if ast.unparse(d.func) == "swag_from"]
        for route in calls:
            if ast.unparse(route.func) != "app.route" or not route.args[0].value.startswith("/api/"):
                continue
            path = re.sub(r"<(?:\w+:)?(\w+)>", r"{\1}", route.args[0].value)
            # Search writes are internal and use named files without @swag_from.
            file = specs[0].removeprefix("/app/") if specs else f"os-yml/{fn.name}.yml"
            op = yaml.safe_load((root / file).read_text())
            op.pop("consumes", None)
            op.pop("produces", None)
            op.pop("components", None)
            op["responses"] = {str(code): response for code, response in op["responses"].items()}
            params = op.setdefault("parameters", [])
            for param in params.copy():
                if param["in"] == "body":
                    op["requestBody"] = {"required": param.get("required", False),
                                         "content": {"application/json": {"schema": param["schema"]}}}
                    params.remove(param)
            names = re.findall(r"{(\w+)}", path)
            for param in params:
                if param["in"] == "path" and len(names) == 1:
                    param["name"] = names[0]
            for name in names:
                if not any(p["name"] == name and p["in"] == "path" for p in params):
                    params.append({"in": "path", "name": name, "required": True, "schema": {"type": "string"}})
            for method in next(ast.literal_eval(k.value) for k in route.keywords if k.arg == "methods"):
                paths.setdefault(path, {})[method.lower()] = op
    return {"paths": paths, "components": {"schemas": components["schemas"]}}


# Controllers without @Operation summaries still need useful entries in Swagger.
SUMMARIES = {
    "PUT transports/{databaseId}": "Select a transport for the replica",
    "POST deliver": "Deliver a queued peer request",
    "GET transports": "List available replication transports",
    "POST purge-prepare": "Prepare permanent deletion on participating sites",
    "POST purge-commit": "Commit permanent deletion on participating sites",
    "POST prepare": "Prepare a database for replication",
    "POST bootstrap": "Queue initial replication of the database",
    "POST replicas": "Queue a new replica for an existing database",
    "POST register": "Register the prepared tables and replica",
    "GET chunks/{index}": "Read a snapshot chunk",
    "PUT chunks/{index}": "Import a snapshot chunk",
    "POST snapshots": "Create a historical snapshot",
    "POST verify": "Verify a historical snapshot",
    "POST reconcile": "Reconcile the imported snapshot with local data",
    "POST imports": "Begin a snapshot import",
    "POST activate": "Prepare tables and activate replication",
    "GET snapshots/{snapshotId}": "Read the snapshot manifest",
    "GET status": "Check the snapshot transfer status",
    "GET checkpoint": "Read the table checkpoint",
    "GET checkpoint-with-inbox": "Read the checkpoint with received events",
    "GET journal": "Read the replication journal",
}


def build(version, raw, dest):
    doc = yaml.safe_load(Path("docs/.openapi/api.base.yaml").read_text())
    if doc["info"]["version"] != version:
        raise ValueError("Update the base API version before publishing")
    doc["externalDocs"]["url"] = f"https://dbrepo-project.github.io/dbrepo-docs/{version}/"
    doc["info"]["description"] = "DBRepo service APIs. Some routes require system or replication credentials."
    for scheme in doc["components"]["securitySchemes"].values():
        if scheme["type"] == "http":
            scheme.pop("in", None)
    paths = doc["paths"] = {}
    schemas = doc["components"]["schemas"] = {}
    lines = ["# REST API", "", f"DBRepo {version}", "",
             "[Swagger UI](../openapi/swagger-ui.html) · [OpenAPI 3.1](../openapi/api.yaml)", "",
             "Select an operation in Swagger UI to inspect parameters, request bodies and responses. "
             "Some service routes require system or replication credentials.", ""]
    for service in ("metadata", "data", "replication", "search", "dashboard"):
        part = (json.loads((raw / f"{service}.json").read_text())
                if service not in ("search", "dashboard") else flask_schema(service))
        if not part["paths"]:
            raise ValueError(f"No paths from {service}")
        # Spring services can define unrelated DTOs with the same short name.
        names = {key: service + "_" + key for key in part["components"]["schemas"]}
        if service == "search":
            names["DatabaseDto"] = "metadata_DatabaseDto"
        part = json.loads(re.sub(r'("#/components/schemas/)([^"]+)"',
                                 lambda m: m[1] + names.get(m[2], m[2]) + '"', json.dumps(part)))
        for key, schema in part["components"]["schemas"].items():
            schemas[names[key]] = schema
        lines.extend([f"## {service.title()} Service", "", "| Method | Path | Summary |", "|---|---|---|"])
        for path, methods in sorted(part["paths"].items()):
            # The old subset result endpoint is a catch-all returning 410 Gone.
            if path.removesuffix("/**").endswith("/subset/{queryId}/result"):
                continue
            for verb, op in sorted(methods.items()):
                for param in op.get("parameters", []):
                    if path == "/api/v1/oai" and param.get("name") == "verb":
                        param.setdefault("schema", {"type": "string"})
                if verb in paths.setdefault(path, {}):
                    raise ValueError(f"Duplicate route {verb} {path}")
                op["operationId"] = service + "_" + verb + "_" + re.sub(r"\W+", "_", path.strip("/"))
                paths[path][verb] = op
                if not op.get("summary"):
                    suffix = path.rsplit("/", 2 if path.endswith("}") else 1)
                    key = verb.upper() + " " + "/".join(suffix[1:])
                    op["summary"] = SUMMARIES[key]
                summary = op["summary"].split("\n")[0].replace("|", r"\|")
                lines.append(f"| {verb.upper()} | `{path}` | {summary} |")
        lines.append("")
    if "/api/v1/database/{databaseId}/replicas" not in paths:
        raise ValueError("Missing replica administration API")
    for ref in re.findall(r'"#/components/schemas/([^"]+)"', json.dumps(doc)):
        if ref not in schemas:
            raise ValueError(f"Unresolved schema {ref}")
    (dest / "openapi.yaml").write_text(yaml.safe_dump(doc, sort_keys=False, allow_unicode=True))
    (dest / "rest.md").write_text("\n".join(lines))
    print(f"{sum(map(len, paths.values()))} operations, {len(schemas)} schemas")


if __name__ == "__main__":
    build(sys.argv[1], Path(sys.argv[2]), Path(sys.argv[3]))
