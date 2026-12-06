package mssqlapi;

import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.security.KeyManagementException;
import java.security.SecureRandom;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import javax.net.ssl.*;

/**
 * Wraps the server SSLContext so that every failed TLS handshake (bad/missing client certificate,
 * plain HTTP on the HTTPS port, protocol mismatch, ...) is written to the console with the peer address.
 * Without this, HttpsServer drops such connections silently.
 */
final class LoggingSsl {
    private LoggingSsl() {}

    static SSLContext wrap(SSLContext real, Set<InetAddress> allowed) {
        return new SSLContext(new Spi(real, allowed), real.getProvider(), real.getProtocol()) {};
    }

    private static final class Spi extends SSLContextSpi {
        final SSLContext real; final Set<InetAddress> allowed;
        Spi(SSLContext real, Set<InetAddress> allowed) { this.real = real; this.allowed = allowed; }

        @Override protected void engineInit(KeyManager[] k, TrustManager[] t, SecureRandom r) throws KeyManagementException {
            real.init(k, t, r);
        }
        @Override protected SSLSocketFactory engineGetSocketFactory() { return real.getSocketFactory(); }
        @Override protected SSLServerSocketFactory engineGetServerSocketFactory() { return real.getServerSocketFactory(); }
        @Override protected SSLEngine engineCreateSSLEngine() { return real.createSSLEngine(); }
        @Override protected SSLEngine engineCreateSSLEngine(String host, int port) {
            return new Engine(real.createSSLEngine(host, port), host, port, allowed);
        }
        @Override protected SSLSessionContext engineGetServerSessionContext() { return real.getServerSessionContext(); }
        @Override protected SSLSessionContext engineGetClientSessionContext() { return real.getClientSessionContext(); }
        @Override protected SSLParameters engineGetDefaultSSLParameters() { return real.getDefaultSSLParameters(); }
        @Override protected SSLParameters engineGetSupportedSSLParameters() { return real.getSupportedSSLParameters(); }
    }

    private static final class Engine extends SSLEngine {
        final SSLEngine e; final String peer; final AtomicBoolean logged = new AtomicBoolean();
        volatile boolean handshakeDone;

        Engine(SSLEngine e, String host, int port, Set<InetAddress> allowed) {
            super(host, port);
            this.e = e;
            this.peer = describe(host, port, allowed);
        }

        /** HttpsServer passes InetSocketAddress.getHostName(), which may be a reverse-DNS name. */
        private static String describe(String host, int port, Set<InetAddress> allowed) {
            if (host == null) return "ip=? port=" + port;
            String ip = host;
            try { ip = InetAddress.getByName(host).getHostAddress(); } catch (Exception ignored) {}
            boolean ok = false;
            try { ok = allowed.contains(InetAddress.getByName(ip)); } catch (Exception ignored) {}
            return "ip=" + ip + (ip.equals(host) ? "" : " host=" + host) + " port=" + port + " ip_allowed=" + ok;
        }

        private SSLException fail(String stage, SSLException ex) {
            if (logged.compareAndSet(false, true))
                Log.error("event=tls_error %s stage=%s handshake_done=%s error=%s",
                        peer, stage, handshakeDone, Log.causes(ex));
            return ex;
        }
        private SSLEngineResult track(SSLEngineResult r) {
            if (r.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.FINISHED) handshakeDone = true;
            return r;
        }

        @Override public SSLEngineResult wrap(ByteBuffer[] src, int off, int len, ByteBuffer dst) throws SSLException {
            try { return track(e.wrap(src, off, len, dst)); } catch (SSLException ex) { throw fail("wrap", ex); }
        }
        @Override public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer[] dst, int off, int len) throws SSLException {
            try { return track(e.unwrap(src, dst, off, len)); } catch (SSLException ex) { throw fail("unwrap", ex); }
        }
        @Override public void closeInbound() throws SSLException {
            try { e.closeInbound(); }
            catch (SSLException ex) {
                // Peer closed TCP without close_notify. After a finished handshake that is routine for curl etc.
                if (!handshakeDone) throw fail("close", ex);
                throw ex;
            }
        }
        @Override public Runnable getDelegatedTask() { return e.getDelegatedTask(); }
        @Override public boolean isInboundDone() { return e.isInboundDone(); }
        @Override public void closeOutbound() { e.closeOutbound(); }
        @Override public boolean isOutboundDone() { return e.isOutboundDone(); }
        @Override public String[] getSupportedCipherSuites() { return e.getSupportedCipherSuites(); }
        @Override public String[] getEnabledCipherSuites() { return e.getEnabledCipherSuites(); }
        @Override public void setEnabledCipherSuites(String[] s) { e.setEnabledCipherSuites(s); }
        @Override public String[] getSupportedProtocols() { return e.getSupportedProtocols(); }
        @Override public String[] getEnabledProtocols() { return e.getEnabledProtocols(); }
        @Override public void setEnabledProtocols(String[] p) { e.setEnabledProtocols(p); }
        @Override public SSLSession getSession() { return e.getSession(); }
        @Override public SSLSession getHandshakeSession() { return e.getHandshakeSession(); }
        @Override public void beginHandshake() throws SSLException {
            try { e.beginHandshake(); } catch (SSLException ex) { throw fail("begin", ex); }
        }
        @Override public SSLEngineResult.HandshakeStatus getHandshakeStatus() { return e.getHandshakeStatus(); }
        @Override public void setUseClientMode(boolean m) { e.setUseClientMode(m); }
        @Override public boolean getUseClientMode() { return e.getUseClientMode(); }
        @Override public void setNeedClientAuth(boolean b) { e.setNeedClientAuth(b); }
        @Override public boolean getNeedClientAuth() { return e.getNeedClientAuth(); }
        @Override public void setWantClientAuth(boolean b) { e.setWantClientAuth(b); }
        @Override public boolean getWantClientAuth() { return e.getWantClientAuth(); }
        @Override public void setEnableSessionCreation(boolean b) { e.setEnableSessionCreation(b); }
        @Override public boolean getEnableSessionCreation() { return e.getEnableSessionCreation(); }
        @Override public SSLParameters getSSLParameters() { return e.getSSLParameters(); }
        @Override public void setSSLParameters(SSLParameters p) { e.setSSLParameters(p); }
        @Override public String getApplicationProtocol() { return e.getApplicationProtocol(); }
        @Override public String getHandshakeApplicationProtocol() { return e.getHandshakeApplicationProtocol(); }
        @Override public void setHandshakeApplicationProtocolSelector(BiFunction<SSLEngine, List<String>, String> s) {
            e.setHandshakeApplicationProtocolSelector(s);
        }
        @Override public BiFunction<SSLEngine, List<String>, String> getHandshakeApplicationProtocolSelector() {
            return e.getHandshakeApplicationProtocolSelector();
        }
    }
}
