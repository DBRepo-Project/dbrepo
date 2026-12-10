class ResponseCodeError(Exception):
    """
    The response code is different from the expected one.
    """
    pass


class UsernameExistsError(Exception):
    """
    The username is already in use by another user.
    """
    pass


class EmailExistsError(Exception):
    """
    The e-mail address is already in use by another user.
    """
    pass


class NameExistsError(Exception):
    """
    The resource with this name exists.
    """
    pass


class NotExistsError(Exception):
    """
    The resource was not found.
    """
    pass


class ForbiddenError(Exception):
    """
    The action is not allows.
    """
    pass


class MalformedError(Exception):
    """
    The data is malformed.
    """
    pass


class QueryStoreError(Exception):
    """
    The data is malformed.
    """
    pass


class MetadataConsistencyError(Exception):
    """
    The service expected metadata that is not present.
    """
    pass


class FormatNotAvailable(Exception):
    """
    The service cannot provide the result in the requested representation.
    """
    pass


class ExternalSystemError(Exception):
    """
    The service could not communicate with the external system.
    """
    pass


class AuthenticationError(Exception):
    """
    The action requires authentication.
    """
    pass


class ServiceConnectionError(Exception):
    """
    The service failed to establish connection.
    """
    pass


class ServiceError(Exception):
    """
    The service failed to perform the requested action.
    """
    pass


class UploadError(Exception):
    """
    The upload was not successful.
    """
    pass


class RequestError(Exception):
    """
    The request cannot be sent.
    """
    pass


class ValidationException(MalformedError, RequestError):
    """Invalid request fields. Each entry in errors contains a field path and a reason."""

    def __init__(self, errors, code="error.validation"):
        self.errors = list(errors)
        self.code = code
        super().__init__("; ".join(f"{e['field']}: {e['reason']}" for e in self.errors))

    @classmethod
    def field(cls, field, reason, code="error.validation"):
        return cls([{"field": field, "reason": reason}], code)

    @classmethod
    def from_pydantic(cls, error, code="error.validation"):
        errors = []
        for detail in error.errors(include_url=False, include_context=False, include_input=False):
            path = ""
            for part in detail["loc"]:
                if isinstance(part, int):
                    path += f"[{part}]"
                else:
                    path = f"{path}.{part}" if path else str(part)
            errors.append({"field": path or "body", "reason": detail["msg"]})
        return cls(errors, code)

    def as_problem(self):
        return {"status": "BAD_REQUEST", "code": self.code, "message": str(self), "errors": self.errors}

    def headers(self, head=False):
        headers = {"Content-Type": "application/problem+json"}
        if head and self.errors:
            from urllib.parse import quote_plus
            headers["X-Validation-Field"] = quote_plus(self.errors[0]["field"][:512])
            headers["X-Validation-Reason"] = quote_plus(self.errors[0]["reason"][:512])
        return headers
