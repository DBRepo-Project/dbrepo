import logging
import os
from dbrepo.api.dto import ApiError, Database
from dbrepo.core.api.exceptions import DashboardAccessError
from dbrepo.core.client.auth import User, AuthServiceClient
from dbrepo.core.client.dashboard import DashboardServiceClient
from flasgger import LazyJSONEncoder, Swagger, swag_from
from flask import Flask, request, Response
from flask_cors import CORS
from flask_httpauth import HTTPTokenAuth, HTTPBasicAuth, MultiAuth
from grafana_client.client import GrafanaClientError
from http import HTTPStatus
from json import dumps
from prometheus_flask_exporter import PrometheusMetrics
from dbrepo.api.exceptions import ValidationException
from werkzeug.exceptions import BadRequest
from pydantic import ValidationError
from typing import List, Any
from requests import RequestException

logging.addLevelName(level=logging.NOTSET, levelName='TRACE')
logging.basicConfig(level=logging.DEBUG)

from logging.config import dictConfig

LOG_PATH = os.getenv("LOG_PATH", "/var/log/app/service/dashboard")

# logging configuration
dictConfig({
    'version': 1,
    'formatters': {
        'default': {
            'format': '[%(asctime)s] %(levelname)s in %(module)s: %(message)s',
        },
        'simple': {
            'format': '[%(asctime)s] [%(levelname)s] %(message)s',
        },
        "ecs": {
            "()": "ecs_logging.StdlibFormatter"
        },
    },
    'handlers': {
        'wsgi': {
            'class': 'logging.StreamHandler',
            'stream': 'ext://flask.logging.wsgi_errors_stream',
            'formatter': 'simple'
        },
        'file': {
            'class': 'logging.handlers.TimedRotatingFileHandler',
            'formatter': 'ecs',
            'filename': f'{LOG_PATH}/app.log',
            'when': 'm',
            'interval': 1,
            'backupCount': 5,
            'encoding': 'utf8'
        },
    },
    'root': {
        'level': os.getenv("LOG_APPLICATION_LEVEL", "debug").upper(),
        'handlers': ['wsgi', 'file']
    }
})

# create app object
app = Flask(__name__)

cors = CORS(app, resources={r"/api/*": {"origins": "*"}})

metrics = PrometheusMetrics(app)
metrics.info("app_info", "Application info", version="0.0.1")
app.config["SWAGGER"] = {"openapi": "3.0.1", "title": "Swagger UI", "uiversion": 3}

token_auth = HTTPTokenAuth(scheme='Bearer')
basic_auth = HTTPBasicAuth()
auth = MultiAuth(token_auth, basic_auth)

swagger_config = {
    "headers": [],
    "specs": [
        {
            "endpoint": "api-docs",
            "route": "/api-docs.json",
            "rule_filter": lambda rule: True,
            "model_filter": lambda tag: True,  # all in
        }
    ],
    "static_url_path": "/flasgger_static",
    "swagger_ui": True,
    "specs_route": "/swagger-ui/",
}

template = {
    "openapi": "3.0.0",
    "info": {
        "title": "Database Repository Dashboard Service API",
        "description": "Service that manages the dashboards",
        "version": "1.9.0",
        "contact": {
            "name": "Prof. Andreas Rauber",
            "email": "andreas.rauber@tuwien.ac.at"
        },
        "license": {
            "name": "Apache 2.0",
            "url": "https://www.apache.org/licenses/LICENSE-2.0"
        },
    },
    "externalDocs": {
        "description": "Sourcecode Documentation",
        "url": "https://www.ifs.tuwien.ac.at/infrastructures/dbrepo/1.10/"
    },
    "servers": [
        {
            "url": "http://localhost",
            "description": "Generated server url"
        },
        {
            "url": "https://test.dbrepo.tuwien.ac.at",
            "description": "Sandbox"
        }
    ],
    "components": {
        "schemas": {
            "ApiError": {
                "properties": {
                    "message": {
                        "example": "Message",
                        "type": "string"
                    },
                    "status": {
                        "example": "BAD_REQUEST",
                        "type": "string"
                    },
                    "code": {
                        "example": "error.dashboard.create",
                        "type": "string"
                    }
                },
                "type": "object"
            },
        },
        "securitySchemes": {
            "bearerAuth": {
                "type": "http",
                "scheme": "bearer",
                "bearerFormat": "JWT",
                "in": "header"
            },
            "basicAuth": {
                "type": "http",
                "scheme": "basic",
                "in": "header"
            }
        },
    }
}

swagger = Swagger(app, config=swagger_config, template=template)
app.config["AUTH_SERVICE_ENDPOINT"] = os.getenv("AUTH_SERVICE_ENDPOINT", "http://localhost:8080")
app.config["AUTH_SERVICE_CLIENT"] = os.getenv("AUTH_SERVICE_CLIENT", "dbrepo-client")
app.config["AUTH_SERVICE_CLIENT_SECRET"] = os.getenv("AUTH_SERVICE_CLIENT_SECRET", "MUwRc7yfXSJwX8AdRMWaQC3Nep1VjwgG")
app.config["BASE_URL"] = os.getenv("BASE_URL", "http://localhost")
app.config["JSON_DATASOURCE_NAME"] = os.getenv('JSON_DATASOURCE_NAME', 'dbrepojson0')
app.config["READONLY_USERNAME"] = os.getenv('READONLY_USERNAME', 'user')
app.config["READONLY_PASSWORD"] = os.getenv('READONLY_PASSWORD', 'user')
app.config["SYSTEM_USERNAME"] = os.getenv('SYSTEM_USERNAME', 'admin')
app.config["SYSTEM_PASSWORD"] = os.getenv('SYSTEM_PASSWORD', 'admin')

app.json_encoder = LazyJSONEncoder

headers = {'Content-Type': 'application/json'}


def dashboard_client():
    return DashboardServiceClient(endpoint=os.getenv('DASHBOARD_UI_ENDPOINT', 'http://localhost:3000'),
                                  username=os.getenv('DASHBOARD_UI_USERNAME', 'admin'),
                                  password=os.getenv('DASHBOARD_UI_PASSWORD', 'admin'),
                                  organization_id=int(os.getenv('DASHBOARD_ORG_ID', '1')))


def auth_client():
    return AuthServiceClient(app.config["AUTH_SERVICE_ENDPOINT"], app.config["AUTH_SERVICE_CLIENT"],
                             app.config["AUTH_SERVICE_CLIENT_SECRET"])


@token_auth.verify_token
def verify_token(token: str) -> bool | User:
    return auth_client().is_valid_token(token)


@basic_auth.verify_password
def verify_password(username: str, password: str) -> Any:
    if username == app.config["SYSTEM_USERNAME"] and password == app.config["SYSTEM_PASSWORD"]:
        return User(id='internal', username=app.config["SYSTEM_USERNAME"], roles=["system"])
    return auth_client().is_valid_password(username, password)


@token_auth.get_user_roles
def get_user_roles(user: User) -> List[str]:
    return auth_client().get_user_roles(user)


@basic_auth.get_user_roles
def get_user_roles(user: User) -> List[str]:
    return auth_client().get_user_roles(user)


@app.errorhandler(BadRequest)
def invalid_json(error):
    return validation_error(ValidationException.field("body", "must contain valid JSON"))


@app.errorhandler(ValidationException)
def validation_error(error):
    return error.as_problem(), 400, {**headers, **error.headers(head=request.method == "HEAD")}


@app.route("/health", methods=["GET"], endpoint="actuator_health")
def health():
    return dict({"status": "UP"}), 200


@app.errorhandler(DashboardAccessError)
def dashboard_access_error(error):
    if error.status_code == 400:
        return validation_error(ValidationException.field("permission", "use View, Edit, Editor, Admin or an empty string to revoke access", "error.dashboard.access"))
    return Response(ApiError(status=HTTPStatus(error.status_code).phrase.upper(), message=str(error),
                             code='error.dashboard.access').model_dump_json(), error.status_code, headers)


@app.errorhandler(RequestException)
@app.errorhandler(GrafanaClientError)
def dashboard_backend_error(error):
    logging.error('Dashboard backend request failed: %s', error)
    return Response(ApiError(status='BAD_GATEWAY', message='Dashboard backend request failed',
                             code='error.dashboard.connection').model_dump_json(), 502, headers)


@app.route('/api/v1/dashboard/user/<string:username>', methods=['HEAD'], endpoint='check_dashboard_user')
@swag_from("/app/ds-yml/check_dashboard_user.yml")
@auth.login_required(role=['system'])
def check_dashboard_user(username: str):
    dashboard_client().require_user(username)
    return Response(), 204, headers


@app.route("/api/v1/dashboard", methods=["POST"], endpoint="create_dashboard")
@metrics.gauge(name='dbrepo_create_dashboard', description='Time needed to create dashboard')
@swag_from("/app/ds-yml/create_dashboard.yml")
@auth.login_required(role=['system'])
def create_dashboard():
    data = request.get_json()
    if not isinstance(data, dict):
        raise ValidationException.field("body", "must be an object", "error.dashboard.malformed")
    errors = []
    for key in ("is_public", "is_schema_public", "owner_username", "database_name"):
        if key not in data:
            errors.append({"field": key, "reason": "is required"})
        elif key in ("is_public", "is_schema_public") and type(data[key]) is not bool:
            errors.append({"field": key, "reason": "must be true or false"})
        elif key in ("database_name", "owner_username") and (not isinstance(data[key], str) or not data[key].strip()):
            errors.append({"field": key, "reason": "must be a non-empty string"})
    if errors:
        raise ValidationException(errors, "error.dashboard.malformed")
    is_public = request.json['is_public']
    is_schema_public = request.json['is_schema_public']
    owner_username = request.json['owner_username']
    logging.debug(f"endpoint create dashboard, is_public={is_public}, is_schema_public={is_schema_public}, "
                  f"owner_username={owner_username}")
    try:
        db = dashboard_client().create(request.json['database_name'], owner_username=owner_username,
                                       is_public=is_public, is_schema_public=is_schema_public)
        return Response(dumps(db)), 201, headers
    except GrafanaClientError as e:
        logging.error(f"Failed to create dashboard: {e.response['message']}")
        dto = ApiError(status=HTTPStatus(e.status_code).phrase.upper(),
                       message=f"Failed to create dashboard: {e.response['message']}", code="error.dashboard.create")
        if e.status_code == 409 or e.status_code == 412:
            dto.code = "error.dashboard.exists"
            return Response(dto.model_dump_json(), 409, headers)
        return Response(dto.model_dump_json(), e.status_code, headers)


@app.route("/api/v1/dashboard/<string:uid>", methods=["PUT"], endpoint="update_dashboard")
@app.route("/api/v1/dashboard/<string:uid>/content", methods=["PUT"],
           defaults={'content_only': True}, endpoint="update_dashboard_content")
@metrics.gauge(name='dbrepo_update_dashboard', description='Time needed to update dashboard')
@swag_from("/app/ds-yml/update_dashboard.yml")
@auth.login_required(role=['system'])
def update_dashboard(uid: str, content_only: bool = False):
    logging.debug(f'endpoint update dashboard, uid={uid}')
    try:
        database = Database.model_validate(request.json)
    except ValidationError as e:
        raise ValidationException.from_pydantic(e, "error.database.malformed") from None
    if database.dashboard_uid != uid:
        raise ValidationException.field("dashboard_uid", "must match the UID in the path", "error.dashboard.malformed")
    if content_only:
        dashboard_client().update_content(database)
    else:
        dashboard_client().update(database)
    return Response(), 202, headers


@app.route("/api/v1/dashboard/<string:uid>/access/<string:username>", methods=["PUT"],
           endpoint="update_dashboard_access")
@metrics.gauge(name='dbrepo_update_dashboard_access', description='Time needed to update dashboard access')
@swag_from("/app/ds-yml/update_dashboard_access.yml")
@auth.login_required(role=['system'])
def update_dashboard_access(uid: str, username: str):
    logging.debug(f'endpoint update dashboard access, uid={uid}, username={username}')
    data = request.get_json()
    if not isinstance(data, dict) or not isinstance(data.get('permission'), str):
        raise ValidationException.field("permission", "a permission string is required", "error.dashboard.malformed")
    dashboard_client().update_access(uid, username, data['permission'])
    return Response(), 202, headers
