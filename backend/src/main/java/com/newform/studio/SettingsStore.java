package com.newform.studio;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

public interface SettingsStore {
    record Entry(String key, String value, String updatedBy, String updatedAt) {}

    static SettingsStore open(DataSource dataSource) {
        return new DbSettingsStore(dataSource);
    }

    List<Entry> list();

    String get(String key);

    void put(String key, String value, UUID updatedBy);

    void delete(String key);
}

final class MemorySettingsStore implements SettingsStore {
    private final Map<String, String> values = new TreeMap<>();

    @Override
    public List<Entry> list() {
        return values.entrySet().stream().map(e -> new Entry(e.getKey(), e.getValue(), null, null)).toList();
    }

    @Override
    public String get(String key) {
        return values.get(key);
    }

    @Override
    public void put(String key, String value, UUID updatedBy) {
        values.put(key, value);
    }

    @Override
    public void delete(String key) {
        values.remove(key);
    }
}

final class DbSettingsStore implements SettingsStore {
    private final DataSource dataSource;

    DbSettingsStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public List<Entry> list() {
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement("""
                     select s.key, s.value, u.login, s.updated_at::text
                     from nf_setting s left join nf_user u on u.id=s.updated_by
                     order by s.key
                     """);
             var rows = statement.executeQuery()) {
            var result = new ArrayList<Entry>();
            while (rows.next()) {
                result.add(new Entry(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4)));
            }
            return result;
        } catch (SQLException e) {
            if ("42P01".equals(e.getSQLState())) return List.of();
            throw new IllegalStateException("无法读取系统设置", e);
        }
    }

    @Override
    public String get(String key) {
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement("select value from nf_setting where key=?")) {
            statement.setString(1, key);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        } catch (SQLException e) {
            if ("42P01".equals(e.getSQLState())) return null;
            throw new IllegalStateException("无法读取系统设置", e);
        }
    }

    @Override
    public void put(String key, String value, UUID updatedBy) {
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement("""
                     insert into nf_setting(key, value, updated_by) values(?, ?, ?)
                     on conflict(key) do update set value=excluded.value, updated_by=excluded.updated_by,
                         updated_at=current_timestamp
                     """)) {
            statement.setString(1, key);
            statement.setString(2, value);
            statement.setObject(3, updatedBy);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("无法保存系统设置", e);
        }
    }

    @Override
    public void delete(String key) {
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement("delete from nf_setting where key=?")) {
            statement.setString(1, key);
            statement.executeUpdate();
        } catch (SQLException e) {
            if (!"42P01".equals(e.getSQLState())) throw new IllegalStateException("无法删除系统设置", e);
        }
    }
}
