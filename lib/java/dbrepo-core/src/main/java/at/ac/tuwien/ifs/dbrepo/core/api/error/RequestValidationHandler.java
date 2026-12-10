package at.ac.tuwien.ifs.dbrepo.core.api.error;

import at.ac.tuwien.ifs.dbrepo.core.exception.FieldException;
import at.ac.tuwien.ifs.dbrepo.core.exception.RequestValidationException;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import org.springframework.beans.TypeMismatchException;
import org.springframework.core.MethodParameter;
import org.springframework.core.ResolvableType;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.util.ReflectionUtils;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.lang.reflect.Field;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;

public abstract class RequestValidationHandler extends ResponseEntityExceptionHandler {

    /** Apply JSON scalar constraints consistently in both services. */
    public static void configureRequestTypes(ObjectMapper mapper) {
        mapper.enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS);
        mapper.disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
        mapper.coercionConfigFor(LogicalType.Boolean)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.String, CoercionAction.Fail);
    }

    // Bean Validation uses Java property names. Report the names the caller sent in JSON.
    private static String wirePath(Class<?> root, String path) {
        ResolvableType type = ResolvableType.forClass(root);
        List<String> parts = new ArrayList<>();
        for (String part : path.split("\\.")) {
            int bracket = part.indexOf('[');
            String name = bracket < 0 ? part : part.substring(0, bracket);
            Field field = ReflectionUtils.findField(type.toClass(), name);
            if (field != null) {
                JsonProperty json = field.getAnnotation(JsonProperty.class);
                if (json != null && !json.value().isEmpty()) name = json.value();
                type = ResolvableType.forField(field);
                if (bracket >= 0) type = type.getGeneric(0);
            }
            parts.add(name + (bracket < 0 ? "" : part.substring(bracket)));
        }
        return String.join(".", parts);
    }

    private static String wirePath(Object bean, Class<?> type, FieldError error) {
        String path = error.getField();
        if (path.contains("[]") && error.contains(ConstraintViolation.class)) {
            var violation = error.unwrap(ConstraintViolation.class);
            path = Objects.requireNonNullElse(indexedPath(bean, path, violation), path);
        }
        return wirePath(type, path);
    }

    // Bean Validation omits the position of a Set element. JSON arrays deserialize in input order.
    private static String indexedPath(Object bean, String path, ConstraintViolation<?> violation) {
        if (bean == null) return null;
        int dot = path.indexOf('.');
        String part = dot < 0 ? path : path.substring(0, dot);
        String rest = dot < 0 ? null : path.substring(dot + 1);
        int start = part.indexOf('[');
        if (start < 0 && rest == null) return bean == violation.getLeafBean() ? part : null;
        String name = start < 0 ? part : part.substring(0, start);
        Field field = ReflectionUtils.findField(bean.getClass(), name);
        if (field == null) return null;
        ReflectionUtils.makeAccessible(field);
        Object value = ReflectionUtils.getField(field, bean);
        if (start < 0) {
            String tail = indexedPath(value, rest, violation);
            return tail == null ? null : part + "." + tail;
        }
        if (!(value instanceof Collection<?> values)) return null;
        int i = -1;
        for (Object element : values) {
            String index = "[" + ++i + "]";
            if (!part.endsWith("[]") && !part.endsWith(index)) continue;
            if (rest == null) {
                if (bean == violation.getLeafBean() && element == violation.getInvalidValue()) return name + index;
            } else {
                String tail = indexedPath(element, rest, violation);
                if (tail != null) return name + index + "." + tail;
            }
        }
        return null;
    }

    private static String expected(Class<?> type) {
        if (type == null) return "has an invalid value";
        if (type.isEnum()) return "must be one of " + Arrays.toString(type.getEnumConstants());
        if (type == UUID.class) return "must be a UUID";
        if (type == Boolean.class || type == boolean.class) return "must be true or false";
        if (type == String.class) return "must be a string";
        if (type == Long.class || type == Integer.class || type == long.class || type == int.class) return "must be an integer";
        if (type.getPackageName().equals("java.time")) return "must be an ISO 8601 date or timestamp";
        if (Collection.class.isAssignableFrom(type) || type.isArray()) return "must be an array";
        if (type == Character.class) return "must be a single character";
        return "has the wrong JSON type or format";
    }

    private static String parameterName(MethodParameter param) {
        RequestParam query = param.getParameterAnnotation(RequestParam.class);
        if (query != null && !query.value().isEmpty()) return query.value();
        PathVariable path = param.getParameterAnnotation(PathVariable.class);
        if (path != null && !path.value().isEmpty()) return path.value();
        return Objects.requireNonNullElse(param.getParameterName(), "body");
    }

    private static FieldViolation unreadable(HttpMessageNotReadableException ex) {
        for (Throwable cause = ex.getCause(); cause != null; cause = cause.getCause()) {
            if (!(cause instanceof JsonMappingException mapping)) continue;
            StringBuilder field = new StringBuilder();
            for (var ref : mapping.getPath()) {
                if (ref.getFieldName() == null) field.append("[").append(ref.getIndex()).append("]");
                else {
                    if (!field.isEmpty()) field.append('.');
                    field.append(ref.getFieldName());
                }
            }
            if (mapping instanceof com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException)
                return new FieldViolation(field.toString(), "is not a recognized field");
            if (mapping instanceof MismatchedInputException mismatch && mismatch.getTargetType() != null && mismatch.getTargetType().isEnum()) {
                var values = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(mismatch.getTargetType().getEnumConstants());
                return new FieldViolation(field.isEmpty() ? "body" : field.toString(), "must be one of " + values);
            }
            return new FieldViolation(field.isEmpty() ? "body" : field.toString(),
                    mapping instanceof MismatchedInputException mismatch ? expected(mismatch.getTargetType()) : "has an invalid format");
        }
        return new FieldViolation("body", ex.getCause() == null ? "a request body is required" : "must contain valid JSON");
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode status, WebRequest request) {
        if (status.value() != 400) return super.handleExceptionInternal(ex, body, headers, status, request);
        List<FieldViolation> errors = new ArrayList<>();
        if (ex instanceof MethodArgumentNotValidException invalid) {
            for (FieldError field : invalid.getBindingResult().getFieldErrors())
                errors.add(new FieldViolation(wirePath(invalid.getBindingResult().getTarget(), invalid.getParameter().getParameterType(), field), field.getDefaultMessage()));
        } else if (ex instanceof HandlerMethodValidationException invalid) {
            for (var result : invalid.getParameterValidationResults()) {
                for (var error : result.getResolvableErrors()) {
                    String name = error instanceof FieldError nested
                            ? wirePath(result.getArgument(), result.getMethodParameter().getParameterType(), nested)
                            : parameterName(result.getMethodParameter());
                    errors.add(new FieldViolation(name, error.getDefaultMessage()));
                }
            }
        } else if (ex instanceof MethodArgumentTypeMismatchException mismatch) {
            Class<?> type = mismatch.getRequiredType();
            if (type != null && Collection.class.isAssignableFrom(type)) {
                Class<?> element = ResolvableType.forMethodParameter(mismatch.getParameter()).getGeneric(0).resolve();
                errors.add(new FieldViolation(mismatch.getName(), "each value " + expected(element)));
            } else {
                errors.add(new FieldViolation(mismatch.getName(), expected(type)));
            }
        } else if (ex instanceof TypeMismatchException mismatch) {
            errors.add(new FieldViolation(Objects.requireNonNullElse(mismatch.getPropertyName(), "body"), expected(mismatch.getRequiredType())));
        } else if (ex instanceof MissingServletRequestParameterException missing) {
            errors.add(new FieldViolation(missing.getParameterName(), "is required"));
        } else if (ex instanceof MissingRequestHeaderException missing) {
            errors.add(new FieldViolation(missing.getHeaderName(), "is required"));
        } else if (ex instanceof MissingServletRequestPartException missing) {
            errors.add(new FieldViolation(missing.getRequestPartName(), "is required"));
        } else if (ex instanceof HttpMessageNotReadableException unreadable) {
            errors.add(unreadable(unreadable));
        }
        if (errors.isEmpty()) return super.handleExceptionInternal(ex, body, headers, status, request);
        var response = validation("error.validation", errors, request);
        return new ResponseEntity<>(response.getBody(), response.getHeaders(), response.getStatusCode());
    }

    @ExceptionHandler(RequestValidationException.class)
    public ResponseEntity<ApiErrorDto> validation(RequestValidationException ex, WebRequest request) {
        return validation("error.validation", ex.getErrors(), request);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiErrorDto> validation(ConstraintViolationException ex, WebRequest request) {
        return validation("error.validation", ex.getConstraintViolations().stream().map(v -> {
            String path = v.getPropertyPath().toString();
            String[] parts = path.split("\\.", 3);
            if (parts.length == 3 && v.getLeafBean() != null) {
                Object[] values = v.getExecutableParameters();
                if (values != null) {
                    for (var node : v.getPropertyPath()) {
                        if (node.getKind() == jakarta.validation.ElementKind.PARAMETER) {
                            int index = node.as(jakarta.validation.Path.ParameterNode.class).getParameterIndex();
                            if (values[index] != null) {
                                String name = parts[2].contains("[]") ? indexedPath(values[index], parts[2], v) : null;
                                return new FieldViolation(wirePath(values[index].getClass(),
                                        Objects.requireNonNullElse(name, parts[2])), v.getMessage());
                            }
                        }
                    }
                }
            }
            return new FieldViolation(parts.length > 1 ? parts[1] : path, v.getMessage());
        }).toList(), request);
    }

    protected ResponseEntity<ApiErrorDto> validation(String code, List<FieldViolation> violations, WebRequest request) {
        List<FieldViolation> errors = violations.stream().distinct()
                .sorted(Comparator.comparing(FieldViolation::field).thenComparing(FieldViolation::reason)).toList();
        var response = ResponseEntity.badRequest().contentType(MediaType.APPLICATION_PROBLEM_JSON);
        // HEAD responses have no body. Keep the first field and reason available to clients.
        if (request instanceof ServletWebRequest servlet && servlet.getHttpMethod() == HttpMethod.HEAD && !errors.isEmpty()) {
            response.header("X-Validation-Field", encode(errors.getFirst().field()));
            response.header("X-Validation-Reason", encode(errors.getFirst().reason()));
        }
        return response.body(ApiErrorDto.builder().status(HttpStatus.BAD_REQUEST).code(code).errors(errors)
                .message(errors.stream().map(e -> e.field() + ": " + e.reason()).collect(Collectors.joining("; "))).build());
    }

    private static String encode(String text) {
        return URLEncoder.encode(text.substring(0, Math.min(text.length(), 512)), StandardCharsets.UTF_8);
    }

    protected ResponseEntity<ApiErrorDto> validation(FieldException ex) {
        var attributes = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        WebRequest request = attributes instanceof org.springframework.web.context.request.ServletRequestAttributes servlet
                ? new ServletWebRequest(servlet.getRequest()) : null;
        return validation(ex.getClass().getAnnotation(ResponseStatus.class).reason(),
                List.of(new FieldViolation(ex.getField(), ex.getMessage())), request);
    }
}
