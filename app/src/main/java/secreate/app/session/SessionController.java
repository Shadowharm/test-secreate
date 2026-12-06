package secreate.app.session;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import secreate.app.api.ApiError;
import secreate.app.api.ApiException;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

@RestController
@RequestMapping(value = "/api/v1", produces = MediaType.APPLICATION_JSON_VALUE)
@Tag(name = "Сессия")
public class SessionController {
    private final AuthenticationManager authenticationManager;
    private final HttpSessionSecurityContextRepository sessionContexts;
    private final HttpSessionCsrfTokenRepository csrfTokens;
    private final SecurityContextLogoutHandler logout = new SecurityContextLogoutHandler();

    public SessionController(AuthenticationManager authenticationManager,
                             HttpSessionSecurityContextRepository sessionContexts,
                             HttpSessionCsrfTokenRepository csrfTokens) {
        this.authenticationManager = authenticationManager;
        this.sessionContexts = sessionContexts;
        this.csrfTokens = csrfTokens;
        logout.setSecurityContextRepository(sessionContexts);
    }

    @GetMapping("/csrf")
    @Operation(summary = "Получить CSRF-токен", description = "Вызовите перед входом и ещё раз после входа.")
    CsrfResponse csrf(@Parameter(hidden = true) CsrfToken token) {
        return new CsrfResponse(token.getToken());
    }

    @PostMapping(value = "/session", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Войти", parameters = @Parameter(
            name = SecurityConfiguration.CSRF_HEADER, in = ParameterIn.HEADER,
            required = true, schema = @Schema(type = "string"),
            description = "Токен из GET /api/v1/csrf для текущей сессии"))
    @ApiResponse(responseCode = "200", description = "Пользователь и новая cookie сессии",
            content = @Content(schema = @Schema(implementation = SessionUser.class)))
    @ApiResponse(responseCode = "400", description = "Некорректное JSON-тело",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "401", description = "Неверные учётные данные",
            content = @Content(schema = @Schema(implementation = ApiError.class),
                    examples = @ExampleObject(value = """
                            {"code":"INVALID_CREDENTIALS","message":"Неверное имя пользователя или пароль."}
                            """)))
    @ApiResponse(responseCode = "403", description = "CSRF_INVALID",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    SessionUser login(@RequestBody Credentials credentials, HttpServletRequest request, HttpServletResponse response) {
        if (credentials.username() == null || !credentials.username().isString()
                || credentials.password() == null || !credentials.password().isString()) {
            throw ApiException.invalidRequest("Укажите имя пользователя и пароль строками.");
        }
        String password = credentials.password().asString();
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw invalidCredentials();
        }

        Authentication authentication;
        try {
            authentication = authenticationManager.authenticate(UsernamePasswordAuthenticationToken.unauthenticated(
                    credentials.username().asString(), password));
        } catch (BadCredentialsException exception) {
            throw invalidCredentials();
        }

        request.changeSessionId();
        csrfTokens.saveToken(null, request, response);
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        sessionContexts.saveContext(context, request, response);
        return SessionUser.from(authentication.getName());
    }

    @GetMapping("/session")
    @Operation(summary = "Получить текущего пользователя", security = @SecurityRequirement(name = "session"))
    @ApiResponse(responseCode = "200", description = "Текущий пользователь",
            content = @Content(schema = @Schema(implementation = SessionUser.class)))
    @ApiResponse(responseCode = "401", description = "AUTH_REQUIRED",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    SessionUser current(@Parameter(hidden = true) Authentication authentication) {
        return SessionUser.from(authentication.getName());
    }

    @DeleteMapping("/session")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Выйти", security = @SecurityRequirement(name = "session"),
            parameters = @Parameter(name = SecurityConfiguration.CSRF_HEADER,
                    in = ParameterIn.HEADER, required = true, schema = @Schema(type = "string"),
                    description = "Токен из GET /api/v1/csrf для текущей сессии"))
    @ApiResponse(responseCode = "204", description = "Сессия завершена", content = @Content)
    @ApiResponse(responseCode = "401", description = "AUTH_REQUIRED",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "403", description = "CSRF_INVALID",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    void logout(@Parameter(hidden = true) Authentication authentication, HttpServletRequest request,
                HttpServletResponse response) {
        logout.logout(request, response, authentication);
        String path = request.getContextPath().isEmpty() ? "/" : request.getContextPath();
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from("JSESSIONID", "")
                .path(path)
                .httpOnly(true)
                .secure(request.isSecure())
                .sameSite("Lax")
                .maxAge(Duration.ZERO)
                .build().toString());
    }

    private static ApiException invalidCredentials() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Неверное имя пользователя или пароль.");
    }

    record Credentials(
            @Schema(type = "string", requiredMode = Schema.RequiredMode.REQUIRED, example = "initiator-1") JsonNode username,
            @Schema(type = "string", format = "password", requiredMode = Schema.RequiredMode.REQUIRED) JsonNode password
    ) {}

    record CsrfResponse(String csrfToken) {}

    record SessionUser(String userId, String displayName, DemoAccount.Role role) {
        static SessionUser from(String userId) {
            DemoAccount account = DemoAccount.byId(userId);
            return new SessionUser(account.userId, account.displayName, account.role);
        }
    }
}
