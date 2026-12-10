import pytest
from app import app
from tests.test_permissions import headers


@pytest.mark.parametrize("method,path,body,field", [
    ("POST", "/api/v1/dashboard", "{", "body"),
    ("POST", "/api/v1/dashboard", "[]", "body"),
    ("POST", "/api/v1/dashboard", '{"database_name":"db","owner_username":"me","is_public":"yes","is_schema_public":true}', "is_public"),
    ("POST", "/api/v1/dashboard", '{"database_name":"   "}', "database_name"),
    ("PUT", "/api/v1/dashboard/example", "{}", "id"),
    ("PUT", "/api/v1/dashboard/example/content", "{}", "id"),
    ("PUT", "/api/v1/dashboard/example/access/student", "{}", "permission"),
    ("PUT", "/api/v1/dashboard/example/access/student", '{"permission":"unknown"}', "permission"),
])
def test_invalid_input(method, path, body, field, headers):
    response = app.test_client().open(path, method=method, data=body, content_type="application/json", headers=headers)
    assert response.status_code == 400
    assert response.is_json
    assert any(e["field"] == field and e["reason"] for e in response.json["errors"])
