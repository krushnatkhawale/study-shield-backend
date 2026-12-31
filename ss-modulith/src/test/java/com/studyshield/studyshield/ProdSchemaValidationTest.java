package com.studyshield.studyshield;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.File;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FEAT-1793560481379: the prod profile validates the existing "ss-prod" schema and does not
 * alter it, through Hibernate or through sql/schema.sql.
 */
class ProdSchemaValidationTest {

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

    @Test
    void prodBootsWithValidationAndCreatesNoPublicCopies() throws Exception {
        String db = databaseWithExistingProdTables();
        List<String> publicBefore = publicTables(db);
        List<String> prodBefore = columns(db, "ss-prod");
        List<String> rowsBefore = rows(db);

        try (ConfigurableApplicationContext ctx = boot(db, "prod", false)) {
            assertThat(ctx.getEnvironment().getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
            assertThat(ctx.getEnvironment().getProperty("spring.sql.init.mode")).isEqualTo("never");
            EntityManagerFactory emf = ctx.getBean(EntityManagerFactory.class);
            assertThat(emf.getProperties().get("hibernate.hbm2ddl.auto")).isEqualTo("validate");
            List<String> prodTables = query(db,
                    "SELECT table_name FROM information_schema.tables WHERE table_schema = 'ss-prod'");
            for (String table : entityTables()) {
                assertThat(prodTables).as("ss-prod table " + table).contains(table);
            }
        }

        assertThat(publicTables(db)).containsExactlyElementsOf(publicBefore);
        assertThat(publicTables(db)).doesNotContainAnyElementsOf(entityTables());
        assertThat(columns(db, "ss-prod")).containsExactlyElementsOf(prodBefore);
        assertThat(rows(db)).containsExactlyElementsOf(rowsBefore);
    }

    @Test
    void defaultProfileKeepsEntityTablesInDevSchema() throws Exception {
        String db = emptyDatabase();
        try (ConfigurableApplicationContext ctx = boot(db, null, false)) {
            assertThat(ctx.getEnvironment().getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("update");
        }
        assertThat(query(db, "SELECT table_name FROM information_schema.tables WHERE table_schema = 'ss-dev'"))
                .containsAll(entityTables());
        assertThat(publicTables(db)).doesNotContainAnyElementsOf(entityTables());
    }

    @Test
    void entityFieldWithoutColumnFailsStartupAndLeavesDatabaseUnchanged() throws Exception {
        String db = databaseWithExistingProdTables();
        List<String> columnsBefore = allColumns(db);
        List<String> rowsBefore = rows(db);

        ConfigurableApplicationContext started = null;
        Throwable failure = null;
        try {
            started = boot(db, "prod", true);
        } catch (Throwable t) {
            failure = t;
        } finally {
            if (started != null) started.close();
        }

        assertThat(failure).as("prod startup must fail when an entity field has no column").isNotNull();
        assertThat(stackTrace(failure)).contains("temporary_drift_field");
        assertThat(query(db, "SELECT table_schema || '.' || table_name FROM information_schema.columns "
                + "WHERE column_name = 'temporary_drift_field'")).isEmpty();
        assertThat(allColumns(db)).containsExactlyElementsOf(columnsBefore);
        assertThat(publicTables(db)).doesNotContainAnyElementsOf(entityTables());
        assertThat(rows(db)).containsExactlyElementsOf(rowsBefore);
    }

    @Test
    void prodBootDoesNotAlterExistingProdTablesThroughSchemaSql() throws Exception {
        String db = databaseWithExistingProdTables();

        // A legacy column makes sql/schema.sql truncate the legacy content chain and drop columns.
        execute(db, "ALTER TABLE \"ss-prod\".content_packs ADD COLUMN subject_id bigint");
        // sql/schema.sql would also rewrite this user's type.
        execute(db, "UPDATE \"ss-prod\".users SET user_type = 'MOBILE' WHERE role = 'ADMIN'");
        List<String> columnsBefore = allColumns(db);
        List<String> rowsBefore = rows(db);

        try (ConfigurableApplicationContext ignored = boot(db, "prod", false)) {
            // Hibernate ignores extra columns, so this boot succeeds.
        }
        assertThat(allColumns(db)).containsExactlyElementsOf(columnsBefore);
        assertThat(rows(db)).containsExactlyElementsOf(rowsBefore);

        // sql/schema.sql would re-add this missing column. Production must refuse instead.
        execute(db, "ALTER TABLE \"ss-prod\".subjects DROP COLUMN display_order");
        List<String> afterRemoval = allColumns(db);
        ConfigurableApplicationContext started = null;
        Throwable failure = null;
        try {
            started = boot(db, "prod", false);
        } catch (Throwable t) {
            failure = t;
        } finally {
            if (started != null) started.close();
        }
        assertThat(failure).isNotNull();
        assertThat(stackTrace(failure)).contains("display_order");
        assertThat(allColumns(db)).containsExactlyElementsOf(afterRemoval);
        assertThat(query(db, "SELECT count(*) FROM \"ss-prod\".subjects")).containsExactly("1");
        assertThat(publicTables(db)).doesNotContainAnyElementsOf(entityTables());

        // Control: the same script does change this database when it is run, so the assertions above
        // would have detected it.
        try (Connection c = connect(db)) {
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(c,
                    new org.springframework.core.io.ClassPathResource("sql/schema.sql"));
        }
        assertThat(query(db, "SELECT column_name FROM information_schema.columns WHERE table_schema = 'ss-prod' "
                + "AND table_name = 'subjects' AND column_name = 'display_order'")).containsExactly("display_order");
    }

    @Test
    void regressionAndTestProfilesStillCreateAndDropTables() throws Exception {
        Path main = mainResources();
        for (String profile : List.of("regression", "test")) {
            var resources = new org.springframework.core.io.FileSystemResource(main.resolve("application-" + profile + ".yml"));
            var docs = new org.springframework.beans.factory.config.YamlPropertiesFactoryBean();
            docs.setResources(resources);
            var props = docs.getObject();
            assertThat(props).isNotNull();
            assertThat(props.getProperty("spring.jpa.hibernate.ddl-auto")).as(profile).isEqualTo("create-drop");
            assertThat(props.getProperty("spring.jpa.properties.hibernate.default_schema")).as(profile).isEqualTo("PUBLIC");
        }
    }

    private ConfigurableApplicationContext boot(String db, String profile, boolean drift) throws Exception {
        return boot(db, profile, drift, false);
    }

    private ConfigurableApplicationContext boot(String db, String profile, boolean drift, boolean legacy) throws Exception {
        Path main = mainResources();
        SpringApplicationBuilder builder = new SpringApplicationBuilder(StudyShieldApplication.class)
                .web(WebApplicationType.NONE);
        if (profile != null) builder.profiles(profile);
        if (drift) {
            builder.initializers(ctx -> ((org.springframework.context.ConfigurableApplicationContext) ctx)
                    .addBeanFactoryPostProcessor(bf -> ((org.springframework.beans.factory.config.ConfigurableListableBeanFactory) bf)
                            .addBeanPostProcessor(new org.springframework.beans.factory.config.BeanPostProcessor() {
                                @Override
                                public Object postProcessBeforeInitialization(Object bean, String name) {
                                    if (bean instanceof org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean f) {
                                        f.setMappingResources("prod-schema-drift-orm.xml");
                                    }
                                    return bean;
                                }
                            })));
        }
        List<String> args = new ArrayList<>(List.of(
                // The test classpath has its own application.yml; boot with the application's real files.
                "--spring.config.location=" + main.toUri(),
                "--spring.datasource.url=jdbc:postgresql://127.0.0.1:" + pgPort + "/" + db,
                "--spring.datasource.username=postgres",
                "--spring.datasource.password=",
                "--spring.datasource.driver-class-name=org.postgresql.Driver",
                "--app.admin-bootstrap.enabled=false",
                "--app.catalog-seeding.enabled=false",
                "--app.jwt.secret=testSecretForTestingOnlyMustBe32BytesLong!",
                "--spring.security.jwt.secret=testSecretForTestingOnlyMustBe32BytesLong!",
                "--spring.main.banner-mode=off"));
        if (legacy) {
            args.add("--spring.jpa.hibernate.ddl-auto=update");
            args.add("--spring.sql.init.mode=always");
        }
        return builder.run(args.toArray(String[]::new));
    }

    private static Path mainResources() throws Exception {
        var urls = ProdSchemaValidationTest.class.getClassLoader().getResources("sql/schema.sql");
        while (urls.hasMoreElements()) {
            URL url = urls.nextElement();
            if ("file".equals(url.getProtocol())) {
                Path p = Path.of(url.toURI()).getParent().getParent();
                if (Files.exists(p.resolve("application-prod.yml"))) return p;
            }
        }
        throw new IllegalStateException("Main application resources not found");
    }

    private String emptyDatabase() throws Exception {
        String db = "db_" + UUID.randomUUID().toString().replace("-", "");
        execute("postgres", "CREATE DATABASE " + db);
        return db;
    }

    /** Creates the database as it existed before this change, then adds rows. */
    private String databaseWithExistingProdTables() throws Exception {
        String db = emptyDatabase();
        try (ConfigurableApplicationContext ignored = prepareLegacyProdDatabase(db)) {
            // Created by the previous update behavior.
        }
        execute(db, "INSERT INTO \"ss-prod\".tv_users (external_id, name, created_at, updated_at) VALUES ('tv-1', 'Family TV', now(), now())");
        execute(db, "INSERT INTO \"ss-prod\".users (email, password, name, role, user_type, active, version, created_at, updated_at) "
                + "VALUES ('existing@example.test', 'x', 'Existing admin', 'ADMIN', 'ADMIN', true, 0, now(), now())");
        execute(db, "INSERT INTO \"ss-prod\".subjects (name, code, active, display_order, created_at, updated_at) VALUES ('Math', 'MATH', true, 1, now(), now())");
        return db;
    }

    private ConfigurableApplicationContext prepareLegacyProdDatabase(String db) throws Exception {
        return boot(db, "prod", false, true);
    }

    private static List<String> entityTables() {
        var scanner = new org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new org.springframework.core.type.filter.AnnotationTypeFilter(Entity.class));
        List<String> tables = new ArrayList<>();
        for (var bd : scanner.findCandidateComponents("com.studyshield.studyshield")) {
            try {
                Table t = Class.forName(bd.getBeanClassName()).getAnnotation(Table.class);
                if (t != null && !t.name().isEmpty()) tables.add(t.name());
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(e);
            }
        }
        assertThat(tables).isNotEmpty();
        return tables;
    }

    private static Connection connect(String db) throws Exception {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + pgPort + "/" + db, "postgres", "");
    }

    private static void execute(String db, String sql) throws Exception {
        try (Connection c = connect(db); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static List<String> query(String db, String sql) throws Exception {
        List<String> result = new ArrayList<>();
        try (Connection c = connect(db); Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            while (r.next()) result.add(r.getString(1));
        }
        return result;
    }

    private static List<String> publicTables(String db) throws Exception {
        return query(db, "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' ORDER BY table_name");
    }

    private static List<String> columns(String db, String schema) throws Exception {
        return query(db, "SELECT table_schema || '.' || table_name || '.' || column_name || ':' || data_type "
                + "FROM information_schema.columns WHERE table_schema = '" + schema + "' "
                + "ORDER BY table_schema, table_name, column_name");
    }

    private static List<String> allColumns(String db) throws Exception {
        List<String> all = new ArrayList<>();
        for (String schema : List.of("public", "ss-dev", "ss-prod")) all.addAll(columns(db, schema));
        return all;
    }

    private static List<String> rows(String db) throws Exception {
        return query(db, """
                SELECT 'tv:' || external_id || ':' || name FROM "ss-prod".tv_users
                UNION ALL SELECT 'user:' || email || ':' || role || ':' || user_type FROM "ss-prod".users
                UNION ALL SELECT 'subject:' || code || ':' || display_order FROM "ss-prod".subjects
                ORDER BY 1
                """);
    }

    private static String stackTrace(Throwable t) {
        var sw = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(sw));
        return sw.toString();
    }

    /** Temporary entity registered only through prod-schema-drift-orm.xml. */
    public static class TvUserWithDrift {
        public Long id;
        public String temporaryDriftField;
        public TvUserWithDrift() {}
    }
}
