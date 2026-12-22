package com.newform.studio;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.DriverManager;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "SPRING_DATASOURCE_URL", matches = "jdbc:postgresql:.*")
class DbSettingsStoreTest {
    @Test
    void storesPlainKeyValueSettingsAndSurvivesNewStoreInstance() throws Exception {
        String url = System.getenv("SPRING_DATASOURCE_URL");
        String user = System.getenv("SPRING_DATASOURCE_USERNAME");
        String password = System.getenv("SPRING_DATASOURCE_PASSWORD");
        String schema = "setting_" + UUID.randomUUID().toString().replace("-", "");
        try (var db = DriverManager.getConnection(url, user, password); var sql = db.createStatement()) {
            sql.execute("create schema " + schema);
            try {
                var source = new PGSimpleDataSource();
                source.setURL(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
                source.setUser(user);
                source.setPassword(password);
                Flyway.configure().dataSource(source).load().migrate();
                var store = new DbSettingsStore(source);
                assertThat(store.list()).isEmpty();
                store.put("model.api_key", "sk-plain-value", null);
                store.put("feature.flag", "on", null);
                var reopened = new DbSettingsStore(source);
                assertThat(reopened.list()).extracting(SettingsStore.Entry::key)
                        .containsExactly("feature.flag", "model.api_key");
                assertThat(reopened.get("model.api_key")).isEqualTo("sk-plain-value");
                try (var rows = db.createStatement().executeQuery("select value from " + schema + ".nf_setting where key='model.api_key'")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString(1)).isEqualTo("sk-plain-value");
                }
                reopened.put("model.api_key", "sk-updated", null);
                assertThat(store.get("model.api_key")).isEqualTo("sk-updated");
                reopened.delete("feature.flag");
                assertThat(store.list()).extracting(SettingsStore.Entry::key).containsExactly("model.api_key");
            } finally {
                sql.execute("drop schema " + schema + " cascade");
            }
        }
    }
}
