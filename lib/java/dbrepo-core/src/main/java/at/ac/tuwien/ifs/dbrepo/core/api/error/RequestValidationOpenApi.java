package at.ac.tuwien.ifs.dbrepo.core.api.error;

import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import org.springdoc.core.customizers.GlobalOpenApiCustomizer;

public class RequestValidationOpenApi implements GlobalOpenApiCustomizer {
    @Override
    public void customise(OpenAPI api) {
        ModelConverters.getInstance().read(ApiErrorDto.class).forEach(api.getComponents()::addSchemas);
        api.getPaths().forEach((path, item) -> {
            if (path.endsWith("/oai")) return;
            item.readOperationsMap().forEach((method, op) -> {
                if (op.getRequestBody() == null && op.getParameters() == null && !op.getResponses().containsKey("400")) return;
                var response = op.getResponses().computeIfAbsent("400",
                        ignored -> new ApiResponse().description("Invalid request field or parameter"));
                if (method == PathItem.HttpMethod.HEAD) {
                    response.setContent(null);
                    for (String name : new String[]{"X-Validation-Field", "X-Validation-Reason"})
                        response.addHeaderObject(name, new Header().description("URL-encoded validation detail").schema(new StringSchema()));
                } else {
                    response.content(new Content().addMediaType("application/problem+json",
                            new io.swagger.v3.oas.models.media.MediaType().schema(new Schema<>().$ref("#/components/schemas/ApiErrorDto"))));
                }
            });
        });
    }
}
