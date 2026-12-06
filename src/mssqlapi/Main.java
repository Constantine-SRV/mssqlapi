package mssqlapi;

import com.sun.net.httpserver.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.*;

public final class Main {
    /** Bump on every build you deploy; printed at startup. */
    static final String VERSION = "1.1.0";

    public static void main(String[] args) throws Exception {
        Path jar = Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Log.info("mssqlapi version=%s jar=%s jar_modified=%s", VERSION, jar, modified(jar));
        Log.captureHttpServerErrors();
        Path file = args.length == 0 ? jar.resolveSibling("mssqlapi.xml") : Path.of(args[0]);
        var config = Config.read(file);
        var tls = LoggingSsl.wrap(Tls.context(config), config.ips());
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
        Log.info("mssqlapi %s HTTPS port %d, allowed ips: %s, allowed cn: %s, routes: %s",
                VERSION, config.port(), config.ips(), config.names(), config.routes().keySet());
    }

    private static String modified(Path jar) {
        try {
            return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
                    .format(Instant.ofEpochMilli(Files.getLastModifiedTime(jar).toMillis()));
        } catch (Exception ex) { return "?"; }
    }

    private static void handle(HttpExchange e, Config c, Driver driver) throws IOException {
        long start = System.nanoTime();
        try {
            if (!c.ips().contains(e.getRemoteAddress().getAddress())) {
                error(e, start, 403, "Forbidden", "ip not in <clients><ip> list"); return;
            }
            var sql = c.routes().get(e.getRequestURI().getRawPath());
            if (sql == null) { error(e, start, 404, "Unknown endpoint", null); return; }
            if (!"GET".equals(e.getRequestMethod())) {
                e.getResponseHeaders().set("Allow","GET");
                error(e, start, 405, "GET required", "method=" + e.getRequestMethod()); return;
            }
            if (e.getRequestURI().getRawQuery() != null) {
                error(e, start, 400, "Unexpected query parameters", "query=" + e.getRequestURI().getRawQuery()); return;
            }
            Database.QueryResult result;
            try { result = Database.query(driver, c, sql); }
            catch (SQLException | LinkageError ex) {
                error(e, start, 503, "Database request failed", ex.getClass().getSimpleName() + ": " + Log.causes(ex)); return;
            }
            send(e, start, 200, result.json(), result.rows(), null);
        } catch (IOException ex) {
            throw ex; // already logged in send()
        } catch (Throwable ex) {
            // Anything else would otherwise be swallowed by HttpsServer at TRACE level.
            Log.error("event=handler_error %s error=%s: %s", who(e), ex.getClass().getName(), Log.causes(ex));
            try { error(e, start, 500, "Internal error", ex.getClass().getSimpleName()); } catch (Exception ignored) {}
        } finally { e.close(); }
    }

    private static void error(HttpExchange e, long start, int status, String message, String reason) throws IOException {
        send(e, start, status, "{\"error\":\"" + message + "\"}", 0, reason == null ? message : message + ": " + reason);
    }

    private static void send(HttpExchange e, long start, int status, String json, int rows, String reason) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        e.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");
        e.getResponseHeaders().set("Cache-Control","no-store");
        try {
            e.sendResponseHeaders(status, bytes.length);
            try (var body = e.getResponseBody()) {
                body.write(bytes);
            }
        } catch (IOException ex) {
            Log.error("%s status=%d ms=%d write_failed=true planned_bytes=%d planned_rows=%d error=%s",
                    who(e), status, ms(start), bytes.length, rows, Log.causes(ex));
            throw ex;
        }
        if (status < 400)
            Log.info("%s status=%d ms=%d bytes=%d rows=%d", who(e), status, ms(start), bytes.length, rows);
        else
            Log.error("%s status=%d ms=%d reason=%s", who(e), status, ms(start), reason);
    }

    private static long ms(long start) { return (System.nanoTime() - start) / 1_000_000; }

    private static String who(HttpExchange e) {
        String cn = "?";
        if (e instanceof HttpsExchange s) {
            try { cn = s.getSSLSession().getPeerPrincipal().getName(); } catch (Exception ignored) {}
        }
        return "ip=" + e.getRemoteAddress().getAddress().getHostAddress() + " client=\"" + cn + "\" " +
                e.getRequestMethod() + " endpoint=" + e.getRequestURI().getRawPath();
    }
}
