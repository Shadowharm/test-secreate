package secreate.app.session;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationTrustResolver;
import org.springframework.security.authentication.AuthenticationTrustResolverImpl;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import tools.jackson.databind.json.JsonMapper;
import secreate.app.api.ApiError;
import secreate.app.integration.IntegrationEvents;

import java.io.IOException;

@Configuration
class SecurityConfiguration {
    static final String CSRF_HEADER = "X-CSRF-Token";
    private static final String SESSION = "/api/v1/session";

    @Bean
    AuthenticationManager authenticationManager(@Value("${secreate.demo.password:}") String demoPassword) {
        var encoder = new BCryptPasswordEncoder();
        var users = new InMemoryUserDetailsManager();
        if (!demoPassword.isBlank()) {
            String passwordHash = encoder.encode(demoPassword);
            for (DemoAccount account : DemoAccount.values()) {
                users.createUser(User.withUsername(account.userId)
                        .password(passwordHash)
                        .roles(account.role.name())
                        .build());
            }
        }
        var provider = new DaoAuthenticationProvider(users);
        provider.setPasswordEncoder(encoder);
        return new ProviderManager(provider);
    }

    @Bean
    HttpSessionSecurityContextRepository sessionContexts() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    HttpSessionCsrfTokenRepository csrfTokens() {
        var repository = new HttpSessionCsrfTokenRepository();
        repository.setHeaderName(CSRF_HEADER);
        return repository;
    }

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http, HttpSessionSecurityContextRepository sessionContexts,
                                    HttpSessionCsrfTokenRepository csrfTokens, JsonMapper json) throws Exception {
        AuthenticationTrustResolver trust = new AuthenticationTrustResolverImpl();
        var integrationEvents = PathPatternRequestMatcher.pathPattern(HttpMethod.POST, IntegrationEvents.PATH);
        return http
                .securityContext(context -> context.securityContextRepository(sessionContexts))
                .csrf(csrf -> csrf.csrfTokenRepository(csrfTokens).ignoringRequestMatchers(integrationEvents))
                .requestCache(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(routes -> routes
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(integrationEvents).permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/csrf", "/actuator/health",
                                "/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs", "/v3/api-docs/**",
                                "/v3/api-docs.yaml").permitAll()
                        .requestMatchers(HttpMethod.POST, SESSION).permitAll()
                        .requestMatchers(SESSION).authenticated()
                        .requestMatchers("/api/v1/tasks", "/api/v1/tasks/**", "/api/v1/reports/**")
                                .hasRole("INITIATOR")
                        .requestMatchers("/api/v1/operator/**").hasRole("OPERATOR")
                        .anyRequest().denyAll())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, error) -> authRequired(json, response))
                        .accessDeniedHandler((request, response, error) -> {
                            if (error instanceof CsrfException) {
                                boolean login = request.getMethod().equals("POST")
                                        && request.getRequestURI().equals(request.getContextPath() + SESSION);
                                if (!login && !trust.isAuthenticated(SecurityContextHolder.getContext().getAuthentication())) {
                                    authRequired(json, response);
                                    return;
                                }
                                writeError(json, response, 403, "CSRF_INVALID", "Получите новый CSRF-токен.");
                                return;
                            }
                            writeError(json, response, 403, "FORBIDDEN", "Действие недоступно для вашей роли.");
                        }))
                .build();
    }

    private static void authRequired(JsonMapper json, HttpServletResponse response) throws IOException {
        writeError(json, response, 401, "AUTH_REQUIRED", "Войдите в систему.");
    }

    private static void writeError(JsonMapper json, HttpServletResponse response, int status,
                                   String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        json.writeValue(response.getOutputStream(), new ApiError(code, message));
    }
}
