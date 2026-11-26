package mssqlapi;

import java.net.URL;
import java.net.URLClassLoader;
import java.sql.*;
import java.util.*;

final class Database {
    static Driver driver(Config config) throws Exception {
        var jar = config.driverJar().toRealPath();
        var dll = config.authDll().toRealPath();
        var loader = new URLClassLoader(new URL[]{jar.toUri().toURL()}, Main.class.getClassLoader()) {
            @Override
            protected String findLibrary(String name) {
                if (name.startsWith("mssql-jdbc_auth-")) {
                    if (!System.mapLibraryName(name).equalsIgnoreCase(dll.getFileName().toString()))
                        throw new UnsatisfiedLinkError("Driver requested " + name + " but authDll is " + dll);
                    return dll.toString();
                }
                return super.findLibrary(name);
            }
        };
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { loader.close(); } catch (Exception ignored) {}
        }));
        return Class.forName("com.microsoft.sqlserver.jdbc.SQLServerDriver", true, loader)
                .asSubclass(Driver.class).getConstructor().newInstance();
    }

    record QueryResult(String json, int rows) {}

    static QueryResult query(Driver driver, Config config, String sql) throws SQLException {
        try (var connection = driver.connect(config.jdbc(), new Properties()); var stmt = connection.createStatement()) {
            stmt.setQueryTimeout(config.queryTimeout());
            boolean rows = stmt.execute(sql);
            while (!rows && stmt.getUpdateCount() != -1) rows = stmt.getMoreResults();
            if (!rows) throw new SQLException("Endpoint returned no result set");
            try (var rs = stmt.getResultSet()) { return json(rs, config.maxChars()); }
        }
    }

    private static QueryResult json(ResultSet rs, int maxChars) throws SQLException {
        var meta = rs.getMetaData();
        List<String> labels = new ArrayList<>();
        Set<String> unique = new HashSet<>();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            String label = meta.getColumnLabel(i);
            if (label.isBlank() || !unique.add(label)) throw new SQLException("Missing/duplicate column label: " + label);
            labels.add(label);
        }
        var out = new StringBuilder("[");
        int rows = 0;
        while (rs.next()) {
            if (rows > 0) out.append(',');
            out.append('{');
            for (int i = 1; i <= labels.size(); i++) {
                if (i > 1) out.append(',');
                quote(out, labels.get(i-1));
                out.append(':');
                Object value = rs.getObject(i);
                if (value == null || value instanceof Number || value instanceof Boolean) out.append(value);
                else if (value instanceof byte[] bytes) quote(out, Base64.getEncoder().encodeToString(bytes));
                else quote(out, rs.getString(i));
                if (out.length() > maxChars - 2) throw new SQLException("Result exceeds maxJsonChars");
            }
            out.append('}');
            rows++;
        }
        return new QueryResult(out.append(']').toString(), rows);
    }

    static void quote(StringBuilder out, String s) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 32 || Character.isSurrogate(c)) out.append(String.format("\\u%04x", (int)c));
                    else out.append(c);
                }
            }
        }
        out.append('"');
    }
}
