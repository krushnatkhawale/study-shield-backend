package com.studyshield.studyshield.user.security;

import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private final JwtAuthFilter jwtAuthFilter;
    private final AuthenticationEntryPoint authenticationEntryPoint;

    public SecurityConfig(JwtAuthFilter jwtAuthFilter,
                          AuthenticationEntryPoint authenticationEntryPoint) {
        this.jwtAuthFilter = jwtAuthFilter;
        this.authenticationEntryPoint = authenticationEntryPoint;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, Environment environment) throws Exception {
        boolean prod = environment.matchesProfiles("prod");
        http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> {
                    if (prod) {
                        // FEAT-1793562293592: in production only admins can read API documentation.
                        auth.requestMatchers(
                                "/swagger-ui", "/swagger-ui/**", "/swagger-ui.html", "/swagger-ui.html/**",
                                "/api-docs", "/api-docs/**", "/api-docs.yaml", "/api-docs.yaml/**",
                                "/v3/api-docs", "/v3/api-docs/**", "/v3/api-docs.yaml", "/v3/api-docs.yaml/**",
                                "/webjars/**", "/scalar", "/scalar/**"
                        ).hasRole("ADMIN");
                    }
                    auth
                        .requestMatchers("/api/auth/**").permitAll()
                        .requestMatchers("/swagger-ui/**").permitAll()
                        .requestMatchers("/api-docs/**").permitAll()
                        .requestMatchers("/actuator/**").permitAll()
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        .requestMatchers("/api/v1/users/**").hasRole("ADMIN")
                        .requestMatchers("/api/v1/admin-users/**").hasRole("ADMIN")
                        .requestMatchers("/api/v1/academic-structure/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/v1/quiz-bundles/rebuild-catalog").hasRole("ADMIN")
                        // FEAT-1793562293589: only admins write the question bank. Parents read questions
                        // and request quiz bundles as before.
                        .requestMatchers(HttpMethod.POST, "/api/v1/questions", "/api/v1/questions/",
                                "/api/v1/questions/bulk", "/api/v1/questions/load").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/v1/questions/*/assign-quiz").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.PUT, "/api/v1/questions/*").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.DELETE, "/api/v1/questions/*").hasRole("ADMIN")
                        .anyRequest().authenticated();
                })
                .exceptionHandling(ex -> ex.authenticationEntryPoint(authenticationEntryPoint))
                .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
