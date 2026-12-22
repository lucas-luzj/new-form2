package com.newform.studio.platform;

import org.flywaydb.core.Flyway;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.postgresql.ds.PGSimpleDataSource;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

final class TestDatabase {
    private TestDatabase() {}

    static String url() {
        return required("SPRING_DATASOURCE_URL");
    }

    static String user() {
        return required("SPRING_DATASOURCE_USERNAME");
    }

    static String password() {
        return required("SPRING_DATASOURCE_PASSWORD");
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("缺少环境变量 " + name);
        return value;
    }

    static PGSimpleDataSource dataSource(String url) {
        var source = new PGSimpleDataSource();
        source.setURL(url);
        source.setUser(user());
        source.setPassword(password());
        source.setPrepareThreshold(0);
        return source;
    }

    static Platform open(String url) {
        var source = dataSource(url);
        Flyway.configure().dataSource(source).load().migrate();
        return new Platform(DSL.using(source, SQLDialect.POSTGRES), new JsonMapper());
    }

    static void pg(String tool, String... args) throws Exception {
        var uri = URI.create(url().replace("jdbc:", ""));
        var command = new ArrayList<>(List.of(Path.of(System.getenv("NEWFORM_RESTORE_BIN"), tool + ".exe").toString(),
                "-h", uri.getHost(), "-p", String.valueOf(uri.getPort()), "-U", user(), "-w"));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).inheritIO();
        process.environment().put("PGPASSWORD", password());
        if (process.start().waitFor() != 0) throw new IllegalStateException(tool + " 执行失败");
    }
}
