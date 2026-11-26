package mssqlapi;

import com.sun.net.httpserver.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.*;
import java.util.concurrent.*;

public final class Main {
    public static void main(String[] args) throws Exception {
        Path jar = Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path file = args.length == 0 ? jar.resolveSibling("mssqlapi.xml") : Path.of(args[0]);
        var config = Config.read(file);
        var tls = Tls.context(config);
        var driver = Database.driver(config);
        var server = HttpsServer.create(new InetSocketAddress(config.port()), config.backlog());
        server.setHttpsConfigurator(new HttpsConfigurator(tls) {
            public void configure(HttpsParameters p) {
                var ssl = tls.getDefaultSSLParameters();
                ssl.setProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
                ssl.setNeedClientAuth(true);
                p.setSSLParameters(ssl);
            }
        });
        var pool = new ThreadPoolExecutor(config.workers(), config.workers(), 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(config.queue()), new ThreadPoolExecutor.CallerRunsPolicy());
        server.setExecutor(pool);
        server.createContext("/", e -> handle(e, config, driver));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { server.stop(2); pool.shutdown(); }));
        server.start();
        System.out.println("mssqlapi HTTPS port " + config.port() + ", routes: " + config.routes().keySet());
    }

    private static void handle(HttpExchange e, Config c, Driver driver) throws IOException {
        try {
            if (!c.ips().contains(e.getRemoteAddress().getAddress())) { error(e,403,"Forbidden"); return; }
            var sql = c.routes().get(e.getRequestURI().getRawPath());
            if (sql == null) { error(e,404,"Unknown endpoint"); return; }
            if (!"GET".equals(e.getRequestMethod())) {
                e.getResponseHeaders().set("Allow","GET"); error(e,405,"GET required"); return;
            }
            if (e.getRequestURI().getRawQuery() != null) { error(e,400,"Unexpected query parameters"); return; }
            Database.QueryResult result;
            try { result = Database.query(driver, c, sql); }
            catch (SQLException | LinkageError ex) {
                System.err.println("Endpoint " + e.getRequestURI().getRawPath() + ": " + ex);
                error(e,503,"Database request failed"); return;
            }
            send(e, 200, result.json(), result.rows());
        } finally { e.close(); }
    }
    private static void error(HttpExchange e, int status, String message) throws IOException {
        send(e,status,"{\"error\":\"" + message + "\"}", 0);
    }
    private static void send(HttpExchange e, int status, String json, int rows) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        e.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");
        e.getResponseHeaders().set("Cache-Control","no-store");
        String peer = e.getRemoteAddress().getAddress().getHostAddress();
        String path = e.getRequestURI().getRawPath();
        try {
            e.sendResponseHeaders(status, bytes.length);
            try (var body = e.getResponseBody()) {
                body.write(bytes);
            }
        } catch (IOException ex) {
            System.err.printf("ip=%s endpoint=%s status=%d write_failed=true planned_bytes=%d planned_rows=%d%n",
                    peer, path, status, bytes.length, rows);
            throw ex;
        }
        System.out.printf("ip=%s endpoint=%s status=%d bytes=%d rows=%d%n",
                peer, path, status, bytes.length, rows);
    }
}
