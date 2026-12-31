package com.studyshield.studyshield;

import com.studyshield.studyshield.user.dto.UserRequest;
import com.studyshield.studyshield.user.service.UserService;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.io.File;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** FEAT-1793562293592: production restricts API docs to admins and hides health details. */
class ProdDocsAndHealthTest {

    private static Path pgDir;
    private static File pgBin;
    private static int pgPort;

    @BeforeAll
    static void startPostgres() throws Exception {
        pgBin = findPostgres();
        assertThat(pgBin).as("PostgreSQL server binaries are required for the prod schema test").isNotNull();
        pgDir = Files.createTempDirectory("prod-schema-pg");
        try (ServerSocket socket = new ServerSocket(0)) {
            pgPort = socket.getLocalPort();
        }
        run(pgBin + "/initdb", "-D", pgDir.resolve("data").toString(), "-U", "postgres", "-A", "trust");
        run(pgBin + "/pg_ctl", "-D", pgDir.resolve("data").toString(), "-l", pgDir.resolve("log").toString(),
                "-o", "-p " + pgPort + " -h 127.0.0.1 -k " + pgDir + " -c fsync=off", "-w", "start");
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (pgDir == null) return;
        try {
            run(pgBin + "/pg_ctl", "-D", pgDir.resolve("data").toString(), "-m", "immediate", "-w", "stop");
        } finally {
            try (var paths = Files.walk(pgDir)) {
                paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
            }
        }
    }

    private static File findPostgres() {
        String configured = System.getenv("TEST_POSTGRES_BIN");
        if (configured != null && new File(configured, "initdb").canExecute()) return new File(configured);
        List<File> candidates = new ArrayList<>();
        File root = new File("/usr/lib/postgresql");
        File[] versions = root.listFiles();
        if (versions != null) {
            for (File v : versions) candidates.add(new File(v, "bin"));
        }
        String path = System.getenv("PATH");
        if (path != null) {
            for (String dir : path.split(File.pathSeparator)) candidates.add(new File(dir));
        }
        for (File c : candidates) {
            if (new File(c, "initdb").canExecute() && new File(c, "pg_ctl").canExecute()
                    && new File(c, "postgres").canExecute()) return c;
        }
        return null;
    }

    private static void run(String... command) throws Exception {
        Process p = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(Files.createTempFile(pgDir, "cmd", ".log").toFile()).start();
        if (!p.waitFor(60, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new IllegalStateException("Timed out: " + String.join(" ", command));
        }
        if (p.exitValue() != 0) {
            throw new IllegalStateException("Command failed (" + p.exitValue() + "): " + String.join(" ", command));
        }
    }


    private static final String PASSWORD = "docsTest123";
    private static final List<String> DOC_PATHS = List.of(
            "/api-docs",
            "/api-docs/",
            "/api-docs.yaml",
            "/api-docs/swagger-config",
            "/v3/api-docs",
            "/v3/api-docs.yaml",
            "/swagger-ui.html",
            "/swagger-ui",
            "/swagger-ui/",
            "/swagger-ui/index.html",
            "/swagger-ui/swagger-initializer.js",
            "/webjars/swagger-ui/5.35.1/index.html",
            "/webjars/swagger-ui/5.35.1/swagger-ui.css",
            "/webjars/swagger-ui/index.html",
            "/actuator/openapi",
            "/actuator/swagger-ui");

    private final HttpClient client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5)).build();

    record Caller(String name, String token, int deniedStatus) {}

    @Test
    void prodHealthIsPublicAndHidesDetailsIncludingWhenDatabaseFails() throws Exception {
        String db = preparedDatabase();
        try (ConfigurableApplicationContext ctx = boot("prod", db, false)) {
            var env = ctx.getEnvironment();
            assertThat(env.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
            assertThat(env.getProperty("spring.jpa.properties.hibernate.default_schema")).isEqualTo("\"ss-prod\"");
            assertThat(env.getProperty("spring.sql.init.mode")).isEqualTo("never");
            assertThat(env.getProperty("management.endpoint.health.show-details")).isEqualTo("never");
            assertThat(env.getProperty("management.endpoint.health.show-components")).isEqualTo("never");

            List<Caller> callers = callers(ctx);
            for (Caller caller : callers) {
                var health = get(ctx, "prod", "/actuator/health", caller, null);
                assertThat(health.statusCode()).isEqualTo(200);
                assertStatusOnly(health.body(), "UP");
            }
            for (String path : List.of("/actuator/health/database", "/actuator/health/db")) {
                var component = get(ctx, "prod", path, callers.get(0), null);
                assertNoHealthDetails(component.body());
            }

            try {
                execute("postgres", "ALTER DATABASE " + db + " WITH ALLOW_CONNECTIONS false");
                execute("postgres", "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '" + db + "'");
                HikariDataSource ds = (HikariDataSource) ctx.getBean(DataSource.class);
                ds.getHikariPoolMXBean().softEvictConnections();

                for (Caller caller : callers) {
                    var down = get(ctx, "prod-db-down", "/actuator/health", caller, null);
                    assertThat(down.statusCode()).isEqualTo(503);
                    assertStatusOnly(down.body(), "DOWN");
                }
                var component = get(ctx, "prod-db-down", "/actuator/health/database", callers.get(0), null);
                assertNoHealthDetails(component.body());
            } finally {
                execute("postgres", "ALTER DATABASE " + db + " WITH ALLOW_CONNECTIONS true");
            }

        }
    }

    @Test
    void prodDocsAreRefusedToAnonymousInvalidAndNonAdminCallers() throws Exception {
        String db = preparedDatabase();
        try (ConfigurableApplicationContext ctx = boot("prod", db, false)) {
            for (Caller caller : callers(ctx)) {
                if (caller.name().equals("admin")) continue;
                for (String path : DOC_PATHS) {
                    assertDenied(ctx, path, caller, null);
                }
                assertDenied(ctx, "/api-docs", caller, "application/yaml");
                assertDenied(ctx, "/api-docs", caller, "text/yaml");
                assertDenied(ctx, "/api-docs", caller, "application/json");
            }
        }
    }

    @Test
    void prodAdminCanReadDocs() throws Exception {
        String db = preparedDatabase();
        try (ConfigurableApplicationContext ctx = boot("prod", db, false)) {
            Caller admin = callers(ctx).stream().filter(c -> c.name().equals("admin")).findFirst().orElseThrow();

            var json = follow(ctx, "prod", "/api-docs", admin);
            assertThat(json.statusCode()).isEqualTo(200);
            assertThat(json.body()).contains("\"openapi\"", "Study Shield - Content Service API");
            var yaml = follow(ctx, "prod", "/api-docs.yaml", admin);
            assertThat(yaml.statusCode()).isEqualTo(200);
            assertThat(yaml.body()).contains("openapi:", "Study Shield - Content Service API");
            for (String path : List.of("/api-docs/swagger-config", "/swagger-ui.html", "/swagger-ui/index.html",
                    "/webjars/swagger-ui/5.35.1/index.html", "/webjars/swagger-ui/5.35.1/swagger-ui.css")) {
                var response = follow(ctx, "prod", path, admin);
                assertThat(response.statusCode()).as("admin GET " + path).isEqualTo(200);
                if (path.contains("swagger-ui") && !path.endsWith(".css")) {
                    assertThat(response.body()).containsIgnoringCase("swagger");
                }
            }
            // Other aliases are either served to the admin or do not exist; none may reject the admin.
            for (String path : DOC_PATHS) {
                var response = follow(ctx, "prod", path, admin);
                assertThat(response.statusCode()).as("admin GET " + path)
                        .isIn(200, 404);
            }
        }
    }

    @Test
    void nonProdProfilesKeepPublicDocsAndHealthDetails() throws Exception {
        for (String profile : Arrays.asList(null, "test", "regression", "local-with-proddb")) {
            boolean postgres = profile == null || profile.equals("local-with-proddb");
            String db = postgres ? newDatabase() : null;
            String label = profile == null ? "default" : profile;
            try (ConfigurableApplicationContext ctx = boot(profile, db, false)) {
                Caller anonymous = new Caller("anonymous", null, 401);
                var health = get(ctx, label, "/actuator/health", anonymous, null);
                assertThat(health.statusCode()).as(label).isEqualTo(200);
                JsonNode node = new ObjectMapper().readTree(health.body());
                assertThat(node.get("status").asText()).as(label).isEqualTo("UP");
                assertThat(node.has("components")).as(label).isTrue();
                assertThat(node.get("components").get("database").get("details").get("connection").asText())
                        .as(label).isEqualTo("healthy");
                var docs = follow(ctx, label, "/api-docs", anonymous);
                var ui = follow(ctx, label, "/swagger-ui/index.html", anonymous);
                assertThat(docs.statusCode()).as(label + " /api-docs").isEqualTo(200);
                assertThat(docs.body()).contains("\"openapi\"");
                assertThat(ui.statusCode()).as(label + " swagger ui").isEqualTo(200);
                assertThat(ui.body()).containsIgnoringCase("swagger");
            }
        }
    }

    private void assertDenied(ConfigurableApplicationContext ctx, String path, Caller caller, String accept)
            throws Exception {
        String current = path;
        for (int i = 0; i < 5; i++) {
            var response = get(ctx, "prod", current, caller, accept);
            final String requested = current;
            assertNoDocs(response.body(), requested, caller);
            assertThat(response.statusCode() >= 200 && response.statusCode() < 300)
                    .as(caller.name() + " GET " + path + " returned success").isFalse();
            if (isRedirect(response)) {
                current = redirectPath(ctx, response);
                continue;
            }
            final String target = path;
            assertThat(response.statusCode()).as(caller.name() + " final GET " + target).isBetween(400, 499);
            if (DOC_PATHS.indexOf(target) < 14) {
                // The existing error handling can turn a forbidden request into 401 on a real server.
                if (caller.name().equals("parent")) {
                    assertThat(response.statusCode()).as(caller.name() + " GET " + target).isIn(401, 403);
                } else {
                    assertThat(response.statusCode()).as(caller.name() + " GET " + target).isEqualTo(401);
                }
            }
            return;
        }
        throw new AssertionError("Too many redirects for " + path);
    }

    private static void assertNoDocs(String body, String path, Caller caller) {
        assertThat(body).as(caller.name() + " GET " + path)
                .doesNotContain("\"openapi\"", "openapi:", "Study Shield - Content Service API",
                        "Swagger UI", "swagger-ui-bundle", "configUrl", "/api/v1/users");
    }

    private static void assertStatusOnly(String body, String status) {
        JsonNode node = new ObjectMapper().readTree(body);
        assertThat(node.get("status").asText()).isEqualTo(status);
        // Spring Boot also advertises its built-in liveness and readiness probe groups.
        assertThat(node.propertyNames()).allMatch(name -> name.equals("status") || name.equals("groups"));
        if (node.has("groups")) {
            assertThat(node.get("groups").toString()).isEqualTo("[\"liveness\",\"readiness\"]");
        }
        assertNoHealthDetails(body);
    }

    private static void assertNoHealthDetails(String body) {
        assertThat(body).doesNotContain("components", "details", "DATABASE_UNAVAILABLE", "PostgreSQL",
                "connection", "diskSpace");
    }

    private List<Caller> callers(ConfigurableApplicationContext ctx) throws Exception {
        UserService users = ctx.getBean(UserService.class);
        if (!users.existsByEmail("docs-admin@example.com")) {
            users.createAdminUser("docs-admin@example.com", PASSWORD, "Docs admin", null, true);
        }
        if (!users.existsByEmail("docs-parent@example.com")) {
            users.create(new UserRequest("docs-parent@example.com", PASSWORD, "Docs parent",
                    null, "PARENT", null, true));
        }
        return List.of(
                new Caller("anonymous", null, 401),
                new Caller("invalid-token", "invalid.token.value", 401),
                new Caller("parent", signIn(ctx, "/api/auth/signin", "docs-parent@example.com"), 403),
                new Caller("admin", signIn(ctx, "/api/auth/admin-signin", "docs-admin@example.com"), 200));
    }

    private String signIn(ConfigurableApplicationContext ctx, String path, String email) throws Exception {
        var request = HttpRequest.newBuilder(base(ctx).resolve(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"loginId\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("sign in").isEqualTo(200);
        return new ObjectMapper().readTree(response.body()).get("sessionId").asText();
    }

    private HttpResponse<String> get(ConfigurableApplicationContext ctx, String profile, String path,
                                     Caller caller, String accept) throws Exception {
        var builder = HttpRequest.newBuilder(base(ctx).resolve(path)).GET();
        if (caller.token() != null) builder.header("Authorization", "Bearer " + caller.token());
        if (accept != null) builder.header("Accept", accept);
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        String output = System.getenv("DOCS_EVIDENCE_FILE");
        if (output != null) {
            String body = response.body() == null ? "" : response.body();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("profile", profile);
            row.put("method", "GET");
            row.put("path", path);
            row.put("caller", caller.name());
            if (accept != null) row.put("accept", accept);
            row.put("status", response.statusCode());
            row.put("location", response.headers().firstValue("Location").orElse(""));
            row.put("body", body.length() <= 1500 ? body : body.substring(0, 300));
            Files.writeString(Path.of(output), new ObjectMapper().writeValueAsString(row) + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }
        return response;
    }

    private HttpResponse<String> follow(ConfigurableApplicationContext ctx, String profile, String path,
                                        Caller caller) throws Exception {
        String current = path;
        for (int i = 0; i < 5; i++) {
            var response = get(ctx, profile, current, caller, null);
            if (!isRedirect(response)) return response;
            current = redirectPath(ctx, response);
        }
        throw new AssertionError("Too many redirects for " + path);
    }

    private static boolean isRedirect(HttpResponse<String> response) {
        return response.statusCode() >= 300 && response.statusCode() < 400
                && response.headers().firstValue("Location").isPresent();
    }

    private static String redirectPath(ConfigurableApplicationContext ctx, HttpResponse<String> response) {
        URI target = base(ctx).resolve(response.headers().firstValue("Location").orElseThrow());
        assertThat(target.getHost()).isEqualTo("127.0.0.1");
        String path = target.getRawPath();
        return target.getRawQuery() == null ? path : path + "?" + target.getRawQuery();
    }

    private static URI base(ConfigurableApplicationContext ctx) {
        return URI.create("http://127.0.0.1:" + ctx.getEnvironment().getProperty("local.server.port"));
    }

    private ConfigurableApplicationContext boot(String profile, String db, boolean legacy) throws Exception {
        SpringApplicationBuilder builder = new SpringApplicationBuilder(StudyShieldApplication.class)
                .web(WebApplicationType.SERVLET);
        if (profile != null) builder.profiles(profile);
        List<String> args = new ArrayList<>(List.of(
                // The test classpath has its own application.yml; boot with the application's real files.
                "--spring.config.location=" + mainResources().toUri(),
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--app.admin-bootstrap.enabled=false",
                "--app.catalog-seeding.enabled=false",
                "--app.academic-structure-seeding.enabled=false",
                "--app.jwt.secret=testSecretForTestingOnlyMustBe32BytesLong!",
                "--spring.security.jwt.secret=testSecretForTestingOnlyMustBe32BytesLong!",
                "--spring.main.banner-mode=off"));
        if (db != null) {
            args.add("--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + pgPort + "/" + db);
            args.add("--spring.datasource.username=postgres");
            args.add("--spring.datasource.password=");
            args.add("--spring.datasource.driver-class-name=org.postgresql.Driver");
            args.add("--spring.datasource.hikari.connection-timeout=1000");
        } else {
            args.add("--spring.datasource.url=jdbc:h2:mem:docs_" + UUID.randomUUID().toString().replace("-", "")
                    + ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE");
        }
        if (legacy) {
            args.add("--spring.jpa.hibernate.ddl-auto=update");
            args.add("--spring.sql.init.mode=always");
        }
        return builder.run(args.toArray(String[]::new));
    }

    private String preparedDatabase() throws Exception {
        String db = newDatabase();
        // Prepare the existing schema as a separate deployment step, before the prod boot under test.
        try (ConfigurableApplicationContext ignored = boot("prod", db, true)) {
        }
        return db;
    }

    private static String newDatabase() throws Exception {
        String db = "db_" + UUID.randomUUID().toString().replace("-", "");
        execute("postgres", "CREATE DATABASE " + db);
        return db;
    }

    private static Path mainResources() throws Exception {
        var urls = ProdDocsAndHealthTest.class.getClassLoader().getResources("sql/schema.sql");
        while (urls.hasMoreElements()) {
            URL url = urls.nextElement();
            if ("file".equals(url.getProtocol())) {
                Path p = Path.of(url.toURI()).getParent().getParent();
                if (Files.exists(p.resolve("application-prod.yml"))) return p;
            }
        }
        throw new IllegalStateException("Main application resources not found");
    }

    private static Connection connect(String db) throws Exception {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + pgPort + "/" + db, "postgres", "");
    }

    private static void execute(String db, String sql) throws Exception {
        try (Connection c = connect(db); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }
}
