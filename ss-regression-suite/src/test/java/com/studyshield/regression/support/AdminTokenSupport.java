
package com.studyshield.regression.support;

import com.studyshield.regression.client.AuthApi;
import com.studyshield.regression.context.AuthContext;
import io.restassured.response.Response;

import java.util.function.Supplier;

/**
 * FEAT-1793562293589: question writes (create, bulk, load, update, delete, assign-quiz) are
 * ADMIN-only. The suite signs in as a parent by default, so question writes run with the
 * regression admin account that application-regression.yml seeds (admin@tests.local), and the
 * scenario's own token is restored afterwards.
 */
public class AdminTokenSupport {

    private static final String REGRESSION_ADMIN_EMAIL = "admin@tests.local";
    private static final String REGRESSION_ADMIN_DEFAULT = "AdminPassw0rd!";

    private final AuthApi authApi;
    private final AuthContext authContext;
    private String adminToken;

    public AdminTokenSupport(AuthApi authApi, AuthContext authContext) {
        this.authApi = authApi;
        this.authContext = authContext;
    }

    public Response asAdmin(Supplier<Response> call) {
        String previous = authContext.getJwtToken();
        authContext.setJwtToken(adminToken());
        try {
            return call.get();
        } finally {
            authContext.setJwtToken(previous);
        }
    }

    private String adminToken() {
        if (adminToken == null) {
            Response response = authApi.adminSignIn(REGRESSION_ADMIN_EMAIL, regressionAdminPassword());
            if (response.getStatusCode() != 200) {
                throw new IllegalStateException("Regression admin sign-in failed: HTTP " + response.getStatusCode());
            }
            adminToken = response.jsonPath().getString("sessionId");
        }
        return adminToken;
    }

    private static String regressionAdminPassword() {
        String fromEnv = System.getenv("REGRESSION_ADMIN_PASSWORD");
        if (fromEnv != null && !fromEnv.isBlank()) {
            return fromEnv;
        }
        // Same default the suite's admin sign-in step uses.
        return REGRESSION_ADMIN_DEFAULT;
    }
}
