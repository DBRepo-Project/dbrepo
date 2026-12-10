import os
import unittest

import pytest
import requests_mock

from dbrepo.RestClient import RestClient
from dbrepo.api.dto import QueryDefinition
from dbrepo.api.exceptions import ForbiddenError, MalformedError, NotExistsError, ValidationException
from dbrepo.api.mapper import query_to_subset


class RestClientUnitTest(unittest.TestCase):

    def test_constructor_succeeds(self):
        # test
        os.environ['REST_API_SECURE'] = 'True'
        response = RestClient()
        self.assertTrue(response.secure)

    def test_constructor_token_succeeds(self):
        with requests_mock.Mocker() as mock:
            # mock
            mock.get('/api/v1/user', json=[])
            # test
            client = RestClient(password='bar')
            client.get_users()
            self.assertEqual('bar', client.password)

    def test_whoami_anonymous_succeeds(self):
        # test
        response = RestClient().whoami()
        self.assertIsNone(response)

    def test_whoami_succeeds(self):
        # test
        response = RestClient(username="foobar").whoami()
        self.assertEqual("foobar", response)


@pytest.mark.parametrize("method,call", [
    ("GET", lambda c: c.get_database("id")),
    ("PUT", lambda c: c.update_view("id", "view", True, False)),
    ("POST", lambda c: c.create_table_data("id", "table", {"value": "abc"})),
    ("DELETE", lambda c: c.delete_table_data("id", "table", {"id": 1})),
])
def test_server_validation_reaches_every_http_method(requests_mock, method, call):
    from requests_mock import ANY
    errors = [{"field": "data.value", "reason": "must be an integer"}]
    requests_mock.register_uri(method, ANY, status_code=400, json={
        "status": "BAD_REQUEST", "code": "error.validation", "errors": errors})
    with pytest.raises(ValidationException) as caught:
        call(RestClient(username="test", password="fixture"))
    assert isinstance(caught.value, MalformedError)
    assert caught.value.errors == errors
    assert str(caught.value) == "data.value: must be an integer"


def test_head_uses_headers_without_a_json_body(requests_mock):
    from requests_mock import ANY
    requests_mock.head(ANY, status_code=400, headers={
        "X-Validation-Field": "tableId", "X-Validation-Reason": "must+be+a+UUID"})
    with pytest.raises(ValidationException) as caught:
        RestClient().get_table_data_count("database", "invalid")
    assert caught.value.errors == [{"field": "tableId", "reason": "must be a UUID"}]


@pytest.mark.parametrize("status,expected", [(403, ForbiddenError), (404, NotExistsError)])
def test_non_validation_errors_keep_their_types(requests_mock, status, expected):
    from requests_mock import ANY
    requests_mock.get(ANY, status_code=status)
    with pytest.raises(expected):
        RestClient().get_database("id")


def test_local_request_fields_are_safe_and_responses_are_separate(requests_mock):
    from pydantic import ValidationError
    with pytest.raises(ValidationException) as caught:
        RestClient().update_view("id", "view", {"secret": "private value"}, True)
    assert caught.value.errors[0]["field"] == "is_public"
    assert "private value" not in str(caught.value)
    assert not requests_mock.called
    requests_mock.get("http://localhost/api/v1/database/id", json={})
    with pytest.raises(ValidationError):
        RestClient().get_database("id")


@pytest.mark.parametrize("page,size,field", [(None, 5, "page"), (0, None, "size"), (-1, 5, "page"), (1, 0, "size")])
def test_partial_or_invalid_pagination_is_not_discarded(requests_mock, page, size, field):
    with pytest.raises(ValidationException) as caught:
        RestClient().get_view_data("db", "view", page=page, size=size)
    assert caught.value.errors[0]["field"] == field
    assert not requests_mock.called


def test_where_filter_without_column_names_the_filter_entry():
    from types import SimpleNamespace
    source = SimpleNamespace(internal_name="table", id="table", columns=[SimpleNamespace(internal_name="id", id="id")])
    query = QueryDefinition(columns=["table.id"], datasources=["table"], filters=[{"type": "where", "operator": "="}])
    with pytest.raises(ValidationException) as caught:
        query_to_subset(SimpleNamespace(tables=[source], views=[]), SimpleNamespace(operators=[]), query)
    assert caught.value.errors[0]["field"] == "filters[0].column"


def test_readonly_credentials_are_named_without_a_request(requests_mock):
    with pytest.raises(ValidationException) as caught:
        RestClient(username="student", password="fixture").create_container(
            name="lab", host="db", image_id="image", privileged_username="admin", privileged_password="private")
    assert [e["field"] for e in caught.value.errors] == ["readonly_username", "readonly_password"]
    assert "private" not in str(caught.value)
    assert not requests_mock.called


def test_boolean_text_is_not_silently_converted(requests_mock):
    with pytest.raises(ValidationException) as caught:
        RestClient(username="student", password="fixture").update_view("db", "view", "yes", True)
    assert caught.value.errors[0]["field"] == "is_public"
    assert not requests_mock.called


@pytest.mark.parametrize("field,value", [("theme", "purple"), ("language", "xx"), ("orcid", "student")])
def test_invalid_user_preferences_identify_the_field(requests_mock, field, value):
    fields = {"theme": "dark", "language": "en", field: value}
    with pytest.raises(ValidationException) as caught:
        RestClient(username="student", password="fixture").update_user("student", **fields)
    assert caught.value.errors[0]["field"] == field
    assert caught.value.errors[0]["reason"]
    assert not requests_mock.called


if __name__ == "__main__":
    unittest.main()
