package secreate.app.api;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeIn;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.annotations.servers.Server;
import io.swagger.v3.oas.models.media.Schema;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Set;

@Configuration
@OpenAPIDefinition(
        info = @Info(title = "Secreate API", version = "1",
                description = "Для входа получите токен в GET /api/v1/csrf и передайте его в X-CSRF-Token. "
                        + "После входа получите новый токен. Браузер передаёт cookie сессии автоматически."),
        servers = @Server(url = "/", description = "Текущий сервер")
)
@SecurityScheme(name = "session", type = SecuritySchemeType.APIKEY, in = SecuritySchemeIn.COOKIE,
        paramName = "JSESSIONID", description = "Выдаётся сервером при входе и передаётся браузером.")
public class OpenApiConfiguration {
    @Bean
    OpenApiCustomizer nullableReferences() {
        return api -> {
            for (Schema<?> model : api.getComponents().getSchemas().values()) {
                if (model.getProperties() != null) {
                    model.getProperties().replaceAll((name, property) -> nullableReference(property));
                }
            }
        };
    }

    private static Schema<?> nullableReference(Schema<?> property) {
        // With OpenAPI 3.1 a type next to a $ref is a constraint, not an alternative to the referenced object.
        if (property.get$ref() != null
                && ("null".equals(property.getType()) || Set.of("null").equals(property.getTypes()))) {
            return new Schema<>().anyOf(List.of(
                    new Schema<>().$ref(property.get$ref()),
                    new Schema<>().types(Set.of("null"))
            ));
        }
        return property;
    }
}
