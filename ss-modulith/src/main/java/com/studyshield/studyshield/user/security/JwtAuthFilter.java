package com.studyshield.studyshield.user.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

@Component
public class JwtAuthFilter extends OncePerRequestFilter {

    private final JwtProvider jwtProvider;
    private final boolean prod;

    public JwtAuthFilter(JwtProvider jwtProvider) {
        this(jwtProvider, false);
    }

    @Autowired
    public JwtAuthFilter(JwtProvider jwtProvider, Environment environment) {
        this(jwtProvider, environment.matchesProfiles("prod"));
    }

    private JwtAuthFilter(JwtProvider jwtProvider, boolean prod) {
        this.jwtProvider = jwtProvider;
        this.prod = prod;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String header = request.getHeader("Authorization");

        if (header != null && header.startsWith("Bearer ")) {
            String token = header.substring(7);
            if (jwtProvider.validateToken(token)) {
                String userId = jwtProvider.getUserIdFromToken(token);
                String email = jwtProvider.getEmailFromToken(token);
                String role = jwtProvider.getRoleFromToken(token);

                List<SimpleGrantedAuthority> authorities = List.of(
                        new SimpleGrantedAuthority("ROLE_" + role));

                UsernamePasswordAuthenticationToken authentication =
                        new UsernamePasswordAuthenticationToken(userId, null, authorities);
                authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));

                SecurityContextHolder.getContext().setAuthentication(authentication);
            } else {
                // Record why the token was rejected so the authentication entry point
                // can tell clients "expired/invalid credentials" apart from "no credentials".
                request.setAttribute(AUTH_ERROR_ATTR, AUTH_ERROR_REJECTED);
            }
        }

        filterChain.doFilter(request, response);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        // In production, documentation requires an admin token, so read the Bearer token there.
        if (prod && (path.startsWith("/swagger-ui") || path.startsWith("/api-docs")
                || path.startsWith("/v3/api-docs") || path.startsWith("/webjars")
                || path.startsWith("/scalar"))) {
            return false;
        }
        // Allow /api/auth/ endpoints (like signin, signup, and validate) to
        // bypass the filter so they can be handled by the AuthController.
        return path.startsWith("/api/auth/")
                || path.startsWith("/swagger-ui")
                || path.startsWith("/api-docs")
                || path.startsWith("/actuator/");
    }

    /** Request attribute key under which the filter records a rejected token reason. */
    public static final String AUTH_ERROR_ATTR = "studyshield.auth_error";

    /** Reason recorded when a Bearer token was present but did not validate. */
    public static final String AUTH_ERROR_REJECTED = "Invalid or expired token";
}
