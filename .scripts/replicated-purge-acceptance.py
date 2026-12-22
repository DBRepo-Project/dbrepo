#!/usr/bin/env python3
"""Exercise archived-table erasure on three disposable local Compose sites.

Use the replication-acceptance.py config format. Set disposable_local_sites=true,
add compose_project to each site and leave the third site out of initial replication.
The three projects must use the stock dbrepo-data-db and dbrepo-gateway-service
service labels, separate databases, locally trusted HTTPS origins resolving to
loopback on the runner, and local PID publication (no external DOI provider).
Use standalone MariaDB (wsrep_on=OFF) at all sites. Use REST replication so the
paused replica gateway isolates every peer delivery. The primary user also needs
create-identifier and publish-identifier.
"""
import argparse
from contextlib import contextmanager, ExitStack
import copy
import datetime
import importlib.util
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import socket
import subprocess
from urllib.parse import quote, urlsplit
from urllib.request import Request

spec = importlib.util.spec_from_file_location("replication_acceptance",
                                              Path(__file__).with_name("replication-acceptance.py"))
live = importlib.util.module_from_spec(spec)
spec.loader.exec_module(live)
require = live.require


def docker(*args, stdin=None):
    # Pin the local engine even if an operator has selected a remote Docker context.
    result = subprocess.run(["docker", "--host", "unix:///var/run/docker.sock", *args],
                            input=stdin, text=True, capture_output=True, timeout=30)
    if result.returncode:
        raise live.Blocked("Local Docker command failed: " + args[0])
    return result.stdout.strip()


def container(site, service):
    project = site.config["compose_project"]
    ids = docker("ps", "-q", "--filter", "label=com.docker.compose.project=" + project,
                 "--filter", "label=com.docker.compose.service=" + service).splitlines()
    if len(ids) != 1:
        raise live.Blocked("Expected one running " + service + " container on " + site.config["name"])
    return ids[0]


def database_sql(site, query):
    connection = 'MYSQL_PWD="$MARIADB_ROOT_PASSWORD" exec mariadb -uroot -NB'
    return docker("exec", "-i", site.data_db, "sh", "-c", connection, stdin=query)


@contextmanager
def hold_updates(site, table):
    database, name = site.db["internal_name"], table["internal_name"]
    require(all(re.fullmatch(r"[a-zA-Z0-9_]+", v) for v in (database, name)), "Invalid fixture SQL identity")
    trigger = "purge_test_" + live.uid(table["id"]).replace("-", "")
    qualified = f"`{database}`.`{trigger}`"
    database_sql(site, f"CREATE TRIGGER {qualified} BEFORE UPDATE ON `{database}`.`{name}` "
                       "FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Held acceptance update'")
    try:
        yield
    finally:
        database_sql(site, f"DROP TRIGGER {qualified}")


def check_physical_table(site, table, present):
    database, name = site.db["internal_name"], table["internal_name"]
    require(all(re.fullmatch(r"[a-zA-Z0-9_]+", v) for v in (database, name)), "Invalid fixture SQL identity")
    query = ("SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='" + database
             + "' AND TABLE_NAME='" + name + "';")
    count = database_sql(site, query)
    require(count == ("1" if present else "0"), "Unexpected physical table state at " + site.config["name"])
    if present:
        count = database_sql(site, "SELECT COUNT(*) FROM `" + database + "`.`" + name + "` FOR SYSTEM_TIME ALL;")
        require(int(count) >= 2, "Fixture history is missing at " + site.config["name"])


def resolve_pid(site, identifier):
    url = site.url + "/pid/" + live.uid(identifier)
    request = Request(url, headers={"Accept": "application/json"})
    with site.http.open(request, timeout=site.timeout) as response:
        require(response.status == 200 and response.url == url, "Published PID failed to resolve locally")
        body = response.read(1024 * 1024 + 1)
    require(len(body) <= 1024 * 1024, "PID record exceeded fixture size")
    return json.loads(body)


class PurgeAcceptance(live.Acceptance):
    @staticmethod
    def table_body(name):
        body = live.Acceptance.table_body(name)
        key = next(column for column in body["columns"] if column["name"] == "replication_key")
        key["type"] = "varchar"
        return body

    def publish(self, subset, label):
        pid_body = {"type": "subset", "database_id": self.primary.db["id"], "query_id": subset["id"],
                    "titles": [{"title": self.name + " " + label}], "publisher": "Local acceptance test",
                    "publication_year": datetime.date.today().year,
                    "creators": [{"creator_name": "Acceptance test", "name_type": "Organizational"}],
                    "descriptions": [{"description": "Disposable test fixture", "type": "Abstract"}]}
        identifier = self.primary.get("/api/v1/identifier", method="POST", body=pid_body, expected=(201,))
        pid = "/api/v1/identifier/" + live.uid(identifier["id"])
        published = self.primary.get(pid + "/publish", method="PUT", expected=(202,))
        require(published["status"] == "published" and published["links"]["data"]
                and resolve_pid(self.primary, identifier["id"])["id"] == identifier["id"],
                "Published PID lacks its initial data link or public citation")
        self.record(self.primary, published, "published PID")
        return published

    def verify_control_pid(self, published, subset):
        citation = resolve_pid(self.primary, published["id"])
        require(citation["status"] == "published" and citation["titles"] == published["titles"]
                and not citation.get("data_unavailable_at"), "Unrelated published citation changed")
        data, headers = self.primary.request(citation["links"]["data"] + "?page=0&size=100")
        require(live.rows(data) == subset["rows"] and headers.get("x-result-hash") == subset["hash"]
                and headers.get("x-integrity") == "verified", "Unrelated PID download changed")

    def exercise(self):
        for site in self.sites:
            host = urlsplit(site.url).hostname
            addresses = socket.getaddrinfo(host, 443, type=socket.SOCK_STREAM)
            require(addresses and all(ipaddress.ip_address(a[4][0]).is_loopback for a in addresses),
                    "Only loopback HTTPS sites are allowed")
            site.data_db = container(site, "dbrepo-data-db")
            metadata = container(site, "dbrepo-metadata-service")
            origin = docker("exec", metadata, "printenv", "BASE_URL")
            require(origin.rstrip("/") == site.url, "Compose project and HTTPS origin differ")
            profiles = docker("exec", metadata, "sh", "-c", 'echo "$SPRING_PROFILES_ACTIVE"')
            require("doi" not in re.split(r"[, ]+", profiles), "External DOI publication must be disabled")
        require(len({s.data_db for s in self.sites}) == 3, "Three independent data stores are required")
        self.report["runner_sha256"] = hashlib.sha256(Path(__file__).read_bytes()).hexdigest()
        self.report["protocol"] = "replicated-archived-table-purge"
        fresh = self.sites.pop()
        primary, replica = self.sites
        gateway = container(replica, "dbrepo-gateway-service")
        fresh.get("/api/replication/status", role="system")
        fresh_user = fresh.get("/api/v1/user/" + quote(fresh.username, safe=""))
        require(fresh_user["username"] == fresh.username, "Fresh replica ordinary user is unavailable")
        require(not any(d["name"] == self.name for d in fresh.get("/api/v1/database", role="system")),
                "Fresh site already has the fixture")
        self.setup()
        victim, control = self.table("withdrawn"), self.table("retained")
        expected = [{"id": 1, "value": "original"}]
        for tables in (victim, control):
            self.write(tables, "POST", "original")
            self.converged(tables, expected, (0, 1))
        subset, unaffected = self.subset(0, victim), self.subset(0, control)
        self.wait(lambda: self.replay(1, unaffected) is None, "replica control subset")
        self.wait(lambda: self.replay(1, subset) is None, "replica affected subset")

        published = self.publish(subset, "withdrawn")
        control_pid = self.publish(unaffected, "retained")
        pid = "/api/v1/identifier/" + published["id"]
        self.verify_control_pid(control_pid, unaffected)
        self.write(victim, "PUT", "before delayed change")
        self.converged(victim, [{"id": 1, "value": "before delayed change"}], (0, 1))
        with ExitStack() as faults:
            trigger = faults.enter_context(ExitStack())
            trigger.enter_context(hold_updates(replica, victim[1]))
            self.write(victim, "PUT", "withdrawn value")
            self.converged(victim, [{"id": 1, "value": "withdrawn value"}], (0,))
            self.converged(victim, [{"id": 1, "value": "before delayed change"}], (1,))
            event = self.exported(victim, "PUT", "withdrawn value")
            payload = copy.deepcopy(event["payload"])
            for kind, path in (("database", primary.dbpath()), ("table", self.path(0, victim))):
                payload[kind]["replica_urls"] = primary.get(path, role="system")["replica_urls"]
            def pending_update():
                for e in primary.get("/api/replication/outbox", role="system"):
                    if (e.get("localDatabaseId") == primary.db["id"] and e.get("localTableId") == victim[0]["id"]
                            and e.get("targetSiteUrl") == replica.url and e.get("operationType") == "DATA_UPDATE"
                            and e.get("status") == "PENDING" and e.get("payloadJson")
                            and json.loads(e["payloadJson"]).get("eventId") == payload["eventId"]):
                        return live.uid(e["id"])
                return None

            pending = self.wait(pending_update, "pending delivery of the retained update")
            self.report["pending_outbox_update"] = pending
            self.save()
            primary.get(self.path(0, victim), method="DELETE", role="system", expected=(202,))
            for i, site in enumerate(self.sites):
                self.wait(lambda: any(t["id"] == victim[i]["id"] and t.get("archived_at")
                                      for t in site.get(site.dbpath() + "?include_archived=true",
                                                        role="system")["tables"]), "archived fixture")
                check_physical_table(site, victim[i], True)

            path = self.path(0, victim) + "/purge"
            reason = {"reason": "Synthetic depositor withdrawal " + self.name}
            primary.get(path, method="POST", body=reason, expected=(403,), parse_json=False)
            docker("pause", gateway)
            faults.callback(docker, "unpause", gateway)
            job = primary.get(path, method="POST", role="system", body=reason, expected=(202,))
            operation = live.uid(job["operationId"])
            self.report["operation_id"] = operation
            self.save()

            def waiting():
                status = primary.get(path, role="system")
                phases = {s["site"]: s["phase"] for s in status["sites"]}
                return (status["operationId"] == operation and status["status"] == "PREPARED"
                        and phases == {primary.url: "PREPARED", replica.url: "WAITING"})

            self.wait(waiting, "primary preparation with offline replica waiting")
            trigger.close()
            fenced = next(e for e in primary.get("/api/replication/outbox", role="system") if e["id"] == pending)
            require(fenced.get("purgeOperationId") == operation and fenced.get("payloadJson"),
                    "Prepared operation did not fence the retained delivery")
            self.report["offline_sites"] = primary.get(path, role="system")["sites"]
            self.save()
            for i, site in enumerate(self.sites):
                check_physical_table(site, victim[i], True)
            require(not primary.get(pid).get("data_unavailable_at"), "PID marked unavailable before commit")
            resumed = primary.get(path, method="POST", role="system", body=reason, expected=(202,))
            require(resumed["operationId"] == operation, "Retry created another purge operation")

        def completed():
            status = primary.get(path, role="system")
            phases = {s["site"]: s["phase"] for s in status["sites"]}
            return (status["status"] == "COMPLETED" and status["operationId"] == operation
                    and phases == {primary.url: "COMPLETED", replica.url: "COMPLETED"})

        self.wait(completed, "durable completion on both sites")
        receipt = primary.get(path, method="POST", role="system", body=reason, expected=(200,))
        require(receipt["operationId"] == operation, "Completed request lost its operation ID")
        self.report["completed_sites"] = receipt["sites"]
        entry = next(e for e in primary.get("/api/replication/outbox", role="system") if e["id"] == pending)
        require(entry["status"] == "CANCELLED" and entry["purgeOperationId"] == operation
                and not entry.get("payloadJson"), "Pending payload survived the completed purge")
        primary.get("/api/replication/outbox/" + pending + "/retry", method="POST",
                    role="system", expected=(409,), parse_json=False)
        self.verify_control_pid(control_pid, unaffected)
        citation = resolve_pid(primary, published["id"])
        require(citation["id"] == published["id"] and citation["status"] == "published" and citation["titles"] == published["titles"]
                and citation["data_unavailable_at"] and not citation["links"].get("data"),
                "Published PID did not retain the citation and withdrawal timestamp")
        primary.get(published["links"]["data"], expected=(410,), parse_json=False)
        for i, site in enumerate(self.sites):
            site.get(site.dbpath() + "/subset/" + subset["id"] + "/data", expected=(410,), parse_json=False)
            check_physical_table(site, victim[i], False)
            self.replay(i, unaffected)
        replica.get(self.path(1, victim) + "/data/replicate", method="PUT", body=payload,
                    role="system", expected=(409, 410), parse_json=False)
        check_physical_table(replica, victim[1], False)

        require(fresh.url not in (primary.get(primary.dbpath(), role="system").get("replica_urls") or {}),
                "Fresh site already participates in this database")
        primary.get(primary.dbpath() + "/replicas", method="POST", role="system",
                    body={"replica_url": fresh.url}, expected=(202,))

        def mapped():
            target = primary.get(primary.dbpath(), role="system")["replica_urls"].get(fresh.url)
            return target and fresh.get("/api/v1/database/" + live.uid(target), role="system")

        fresh.db = self.wait(mapped, "fresh replica database")
        require(fresh.db["name"] == self.name, "Fresh replica fixture mismatch")
        self.sites.append(fresh)
        fresh.get(fresh.dbpath() + "/replication-access", method="PUT", role="system",
                  body={"local_username": fresh.username}, expected=(200, 202))
        source_table = live.uid(victim[0]["id"])
        fresh_purge = fresh.dbpath() + "/table/" + source_table + "/purge"
        self.wait(lambda: fresh.get(fresh_purge, role="system").get("status") == "COMPLETED",
                  "installed purge tombstone")
        require(fresh.get(fresh_purge, role="system")["operationId"] == operation,
                "Fresh replica installed a different purge")
        self.wait(lambda: self.replay(2, unaffected) is None, "unrelated historical subset and hash on fresh replica")
        payload["database"]["replica_urls"][fresh.url] = fresh.db["id"]
        payload["table"]["replica_urls"][fresh.url] = source_table
        fresh.get(fresh.dbpath() + "/table/" + source_table + "/data/replicate", method="PUT",
                  body=payload, role="system", expected=(404, 409, 410), parse_json=False)
        check_physical_table(fresh, victim[0], False)
        require(all(t["internal_name"] != victim[0]["internal_name"]
                    for t in fresh.get(fresh.dbpath(), role="system")["tables"]), "Fresh replica lists purged table")
        self.verify_control_pid(control_pid, unaffected)
        self.report["control_result_hash"] = unaffected["hash"]
        self.report["status"] = "PASS"
        self.save()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--allow-writes", action="store_true", required=True)
    parser.add_argument("--allow-faults", action="store_true", required=True)
    parser.add_argument("--wait", type=int, default=900)
    parser.set_defaults(http_timeout=15, poll=2)
    args = parser.parse_args()
    config = json.loads(args.config.read_text())
    if config.get("disposable_local_sites") is not True or not 1 <= args.wait <= 3600:
        parser.error("Use disposable_local_sites=true and a bounded wait of 1..3600 seconds")
    os.umask(0o077)
    runner = PurgeAcceptance(config, args)
    with args.report.open("x"):
        pass
    try:
        runner.exercise()
    except Exception as error:
        runner.report.update(status="BLOCKED" if isinstance(error, live.Blocked) else "FAIL",
                             reason=str(error) if isinstance(error, (live.Blocked, live.Failed)) else type(error).__name__)
        runner.save()
        print(json.dumps({k: runner.report[k] for k in ("status", "reason")}))
        return 2 if isinstance(error, live.Blocked) else 1
    print("All distributed purge checks passed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
