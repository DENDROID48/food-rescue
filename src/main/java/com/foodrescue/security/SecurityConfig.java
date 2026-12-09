package com.foodrescue.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.foodrescue.config.SecurityProperties;
import com.foodrescue.repository.UserRepository;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.web.header.writers.DelegatingRequestMatcherHeaderWriter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.header.writers.StaticHeadersWriter;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.security.web.util.matcher.NegatedRequestMatcher;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Who may call what.
 *
 * <ul>
 *   <li>Anyone: register, log in, search food, view food and product photos, look up addresses, the web page.</li>
 *   <li>CONSUMER: reserve, claim free items, own orders, drop alerts and the notification inbox.</li>
 *   <li>STORE_OWNER: everything under /stores (StoreService also checks they own the store).</li>
 *   <li>ADMIN: everything under /admin.</li>
 * </ul>
 *
 * <p>Requests are stateless: there is no session cookie, every API call carries the login
 * token. Because no cookie is sent automatically, CSRF protection is not needed.</p>
 */
@Configuration
public class SecurityConfig implements WebMvcConfigurer {

    /**
     * The page's own files, Leaflet (unpkg), Google Fonts, OpenStreetMap tiles, and the free image
     * model for listing suggestions (jsDelivr, its weights from Google's and Kaggle's storage).
     * 'unsafe-inline' for styles only: the page sets a few style attributes (animation delays).
     * The browser itself also fetches the font stylesheet, hence the fonts in connect-src.
     */
    static final String CONTENT_SECURITY_POLICY = String.join("; ",
            "default-src 'self'",
            // 'unsafe-eval' only because the image model (TensorFlow.js) builds code at run time. Inline
            // and injected scripts stay blocked, which is what stops cross-site scripting.
            "script-src 'self' 'unsafe-eval' https://unpkg.com https://cdn.jsdelivr.net",
            "style-src 'self' 'unsafe-inline' https://fonts.googleapis.com https://unpkg.com",
            "font-src 'self' https://fonts.gstatic.com",
            "img-src 'self' data: blob: https://*.tile.openstreetmap.org https://unpkg.com",
            "connect-src 'self' https://fonts.googleapis.com https://fonts.gstatic.com https://cdn.jsdelivr.net https://tfhub.dev https://www.kaggle.com https://*.kaggle.com https://storage.googleapis.com https://*.googleusercontent.com",
            "worker-src 'self'",
            "manifest-src 'self'",
            "object-src 'none'",
            "base-uri 'self'",
            "form-action 'self'",
            "frame-ancestors 'self'");

    private final CurrentUserArgumentResolver currentUserArgumentResolver;
    private final ObjectMapper objectMapper;

    public SecurityConfig(CurrentUserArgumentResolver currentUserArgumentResolver, ObjectMapper objectMapper) {
        this.currentUserArgumentResolver = currentUserArgumentResolver;
        this.objectMapper = objectMapper;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(headers -> headers
                        // The H2 console (dev profile only) is shown in a frame of its own page.
                        .frameOptions(HeadersConfigurer.FrameOptionsConfig::sameOrigin)
                        .referrerPolicy(r -> r.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
                        .addHeaderWriter(new StaticHeadersWriter("Permissions-Policy",
                                "geolocation=(self), camera=(), microphone=(), payment=(), usb=()"))
                        // Which sites the page may load from. The H2 console needs inline scripts, so it is left out.
                        .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(
                                new NegatedRequestMatcher(new AntPathRequestMatcher("/h2-console/**")),
                                new StaticHeadersWriter("Content-Security-Policy", CONTENT_SECURITY_POLICY))))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/login", "/api/v1/users",
                                "/api/v1/auth/password-reset", "/api/v1/auth/password-reset/confirm").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/food-items/nearby", "/api/v1/food-items/*/photo",
                                "/api/v1/geocode", "/api/v1/geocode/**", "/api/v1/template-photos/*",
                                "/api/v1/push/public-key", "/api/v1/settings", "/api/v1/health").permitAll()
                        .requestMatchers("/api/v1/me/push-subscriptions", "/api/v1/me/push-subscriptions/**").authenticated()
                        .requestMatchers("/api/v1/food-items/*/reservations", "/api/v1/food-items/*/free-claims",
                                "/api/v1/orders/**", "/api/v1/users/me/eligibility-request", "/api/v1/me/**").hasRole("CONSUMER")
                        .requestMatchers("/api/v1/stores/**").hasRole("STORE_OWNER")
                        .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                        .requestMatchers("/api/**").authenticated()
                        // The web page, its files, the error page and the dev H2 console.
                        .anyRequest().permitAll())
                .oauth2ResourceServer(oauth -> oauth
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter()))
                        .authenticationEntryPoint((request, response, ex) ->
                                writeProblem(response, HttpStatus.UNAUTHORIZED, "Please sign in (missing, invalid or expired login token)")))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, ex) ->
                                writeProblem(response, HttpStatus.UNAUTHORIZED, "Please sign in"))
                        .accessDeniedHandler((request, response, ex) ->
                                writeProblem(response, HttpStatus.FORBIDDEN, "Your account type cannot do this")));
        return http.build();
    }

    /** Same JSON error format as GlobalExceptionHandler, for errors raised before a controller runs. */
    private void writeProblem(HttpServletResponse response, HttpStatus status, String detail) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        objectMapper.writeValue(response.getOutputStream(), ProblemDetail.forStatusAndDetail(status, detail));
    }

    /** Turns the "role" claim of the token into a Spring authority such as ROLE_CONSUMER. */
    private JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtGrantedAuthoritiesConverter authorities = new JwtGrantedAuthoritiesConverter();
        authorities.setAuthoritiesClaimName(TokenService.ROLE_CLAIM);
        authorities.setAuthorityPrefix("ROLE_");

        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(authorities);
        return converter;
    }

    private SecretKey signingKey(SecurityProperties properties) {
        return new SecretKeySpec(properties.jwtSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    @Bean
    public JwtEncoder jwtEncoder(SecurityProperties properties) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(signingKey(properties)));
    }

    /** Checks the signature, the expiry time and that the token was issued by this application. */
    @Bean
    public JwtDecoder jwtDecoder(SecurityProperties properties, UserRepository userRepository) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(signingKey(properties))
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        // Also refuses tokens of deleted accounts and tokens from before a password change.
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(TokenService.ISSUER), new AccountTokenValidator(userRepository)));
        return decoder;
    }

    /** BCrypt is slow on purpose, which makes guessing passwords from a stolen database expensive. */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(currentUserArgumentResolver);
    }
}
