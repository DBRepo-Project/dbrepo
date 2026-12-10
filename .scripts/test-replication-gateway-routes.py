#!/usr/bin/env python3
"""Check first-match regex routing in both shipped Nginx configurations."""

from pathlib import Path
import re
import unittest


ROOT = Path(__file__).resolve().parents[1]
DATABASE = "11111111-1111-4111-8111-111111111111"
TABLE = "22222222-2222-4222-8222-222222222222"
BASE = f"/api/v1/database/{DATABASE}"


class ReplicationGatewayRoutesTest(unittest.TestCase):
    def test_table_and_outbox_routes(self):
        for filename in ("dbrepo-gateway-service/dbrepo.conf", "helm/dbrepo/files/dbrepo.conf"):
            config = (ROOT / filename).read_text()
            locations = re.findall(r'location ~ "([^"]+)"\s*\{(.*?)\n\s*}', config, re.S)
            cases = {f"{BASE}/table/{TABLE}/{suffix}": "data-service"
                     for suffix in ("timestamps", "timestamps/tuple-key", "data", "data/replicate", "history", "statistic")}
            cases[f"{BASE}/replication/activate"] = "data-service"
            cases[f"{BASE}/replication/outbox"] = "data-service"
            cases[f"{BASE}/replication/journal?after=0&limit=100"] = "data-service"
            for suffix in ("snapshots", "snapshots/imports", f"snapshots/{TABLE}/reconcile", f"snapshots/{TABLE}/chunks/0"):
                cases[f"{BASE}/replication/{suffix}"] = "data-service"
            cases[f"{BASE}/table/{TABLE}"] = "metadata-service"
            cases[f"{BASE}/subset/{TABLE}/data"] = "data-service"
            cases[f"{BASE}/view/{TABLE}/data"] = "data-service"
            cases = {path.replace("-4111-", f"-{database_version}111-")
                         .replace("-4222-", f"-{table_version}222-"): service
                     for path, service in cases.items()
                     for database_version in (3, 4, 5, 7)
                     for table_version in (3, 4, 5, 7)}
            for path, service in cases.items():
                with self.subTest(config=filename, path=path):
                    block = next((body for pattern, body in locations if re.search(pattern, path)), None)
                    self.assertIsNotNone(block, path)
                    if "http://$table_backend;" in block:
                        self.assertEqual(service, "data-service")
                        self.assertIn("default table_data_backend;", config)
                        self.assertRegex(config, r"upstream table_data_backend \{ server data-service(?::8080)?;")
                    else:
                        self.assertRegex(block, rf"proxy_pass\s+http://{service}(?::8080)?;")
                    self.assertNotIn("limit_except", block)


if __name__ == "__main__":
    unittest.main()
