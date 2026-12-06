package mssqlapi;

import java.io.PrintStream;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.net.ssl.SSLException;

/** Console log with a timestamp on every line. */
final class Log {
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    // JUL keeps loggers weakly; hold a strong reference so our handler/level are not lost.
    private static Logger httpServerLogger;

    private Log() {}

    static void info(String format, Object... args) { print(System.out, format, args); }
    static void error(String format, Object... args) { print(System.err, format, args); }

    private static synchronized void print(PrintStream out, String format, Object... args) {
        out.println(LocalDateTime.now().format(TS) + " " + String.format(format, args));
        out.flush();
    }

    /** "msg1 <- msg2 <- msg3" over the cause chain (class name when message is null). */
    static String causes(Throwable t) {
        var sb = new StringBuilder();
        String last = null;
        for (int depth = 0; t != null && depth < 8; t = t.getCause(), depth++) {
            String m = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            if (last != null && last.contains(m)) continue; // JSSE repeats the cause text in the wrapper
            if (sb.length() > 0) sb.append(" <- ");
            sb.append(m);
            last = m;
        }
        return sb.toString().replace('\n', ' ').replace('\r', ' ');
    }

    /**
     * com.sun.net.httpserver logs connection failures only at TRACE (JUL FINER), so they never reach
     * the console. Catch them here. TLS failures are already logged with the peer address by
     * LoggingSsl, so SSLException records are skipped to avoid duplicates.
     */
    static void captureHttpServerErrors() {
        httpServerLogger = Logger.getLogger("com.sun.net.httpserver");
        httpServerLogger.setLevel(Level.FINER);
        httpServerLogger.addHandler(new Handler() {
            @Override public void publish(LogRecord r) {
                Throwable t = r.getThrown();
                if (t == null || t instanceof SSLException || t.getCause() instanceof SSLException) return;
                if ("connection closed for reading".equals(t.getMessage()))
                    error("event=connection_closed_before_tls (TCP connect + close without TLS, e.g. port check/probe)");
                else
                    error("event=httpserver_error where=%s error=%s: %s",
                            r.getMessage(), t.getClass().getSimpleName(), causes(t));
            }
            @Override public void flush() {}
            @Override public void close() {}
        });
    }
}
