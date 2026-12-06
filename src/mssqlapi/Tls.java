package mssqlapi;

import javax.naming.ldap.LdapName;
import javax.net.ssl.*;
import java.net.Socket;
import java.nio.file.Files;
import java.security.*;
import java.security.cert.*;
import java.util.*;

final class Tls {
    // Set before building when using server.pfx.
    private static final char[] PFX_PASSWORD = "CHANGE-ME".toCharArray();

    static SSLContext context(Config c) throws Exception {
        var t = c.tls();
        KeyStore keys = KeyStore.getInstance(t.getAttribute("keyStore"));
        String alias = Config.required(t.getAttribute("alias"), "server key alias");
        Log.info("TLS server identity: store=%s provider=%s alias=%s user=%s java=%s arch=%s",
                keys.getType(), keys.getProvider().getName(), alias, System.getProperty("user.name"),
                System.getProperty("java.version"), System.getProperty("os.arch"));
        boolean pfx = keys.getType().equalsIgnoreCase("PKCS12");
        if (pfx) {
            try (var in = Files.newInputStream(c.directory().resolve(t.getAttribute("file")))) { keys.load(in, PFX_PASSWORD); }
        } else { keys.load(null, null); }
        if (!keys.containsAlias(alias))
            throw new KeyStoreException("TLS alias '" + alias + "' missing. Available aliases: " +
                    Collections.list(keys.aliases()));
        if (keys.getCertificate(alias) instanceof X509Certificate leaf) {
            var fingerprint = MessageDigest.getInstance("SHA-256").digest(leaf.getEncoded());
            Log.info("TLS certificate: subject=%s issuer=%s SHA-256=%s",
                    leaf.getSubjectX500Principal(), leaf.getIssuerX500Principal(),
                    HexFormat.ofDelimiter(":").withUpperCase().formatHex(fingerprint));
        }
        if (keys.isCertificateEntry(alias))
            throw new KeyStoreException("TLS alias '" + alias + "' is a trustedCertEntry. " +
                    "The provider exposes the certificate without a private key for this process.");
        var candidate = keys.getKey(alias, pfx ? PFX_PASSWORD : null);
        if (!(candidate instanceof PrivateKey key))
            throw new KeyStoreException("TLS alias '" + alias + "' did not return a private key");
        var certs = keys.getCertificateChain(alias);
        if (certs == null || certs.length == 0)
            throw new KeyStoreException("Private key found but certificate chain missing for TLS alias '" + alias + "'");
        Log.info("TLS private key available: algorithm=%s chainLength=%d", key.getAlgorithm(), certs.length);
        var chain = Arrays.copyOf(certs, certs.length, X509Certificate[].class);
        var km = new ServerKey(alias, key, chain);
        var roots = new HashSet<X509Certificate>();
        if (t.getAttribute("trust").equals("pem")) {
            try (var in = Files.newInputStream(c.directory().resolve(t.getAttribute("caFile")))) {
                for (var cert : CertificateFactory.getInstance("X.509").generateCertificates(in)) roots.add((X509Certificate) cert);
            }
        } else {
            var store = KeyStore.getInstance(t.getAttribute("trust"));
            store.load(null, null);
            for (String a : Collections.list(store.aliases()))
                if (store.getCertificate(a) instanceof X509Certificate cert) roots.add(cert);
        }
        roots.removeIf(cert -> cert.getBasicConstraints() < 0);
        if (roots.isEmpty()) throw new KeyStoreException("No trusted CA certificates");
        var ctx = SSLContext.getInstance("TLS");
        ctx.init(new KeyManager[]{km}, new TrustManager[]{new Clients(roots, c.names())}, null);
        return ctx;
    }

    private static final class ServerKey extends X509ExtendedKeyManager {
        final String alias; final PrivateKey key; final X509Certificate[] chain;
        ServerKey(String alias, PrivateKey key, X509Certificate[] chain) {
            this.alias = alias; this.key = key; this.chain = chain;
        }
        String select(String type) { return key.getAlgorithm().equalsIgnoreCase(type) ? alias : null; }
        public String chooseEngineServerAlias(String type, Principal[] i, SSLEngine e) { return select(type); }
        public String chooseServerAlias(String type, Principal[] i, Socket s) { return select(type); }
        public String[] getServerAliases(String type, Principal[] i) { return select(type) == null ? null : new String[]{alias}; }
        public PrivateKey getPrivateKey(String a) { return alias.equals(a) ? key : null; }
        public X509Certificate[] getCertificateChain(String a) { return alias.equals(a) ? chain.clone() : null; }
        public String[] getClientAliases(String t, Principal[] i) { return null; }
        public String chooseClientAlias(String[] t, Principal[] i, Socket s) { return null; }
    }

    private static final class Clients extends X509ExtendedTrustManager {
        final Set<TrustAnchor> anchors = new HashSet<>();
        final X509Certificate[] issuers;
        final Set<String> names;
        Clients(Set<X509Certificate> roots, Set<String> names) {
            roots.forEach(r -> anchors.add(new TrustAnchor(r,null)));
            issuers = roots.toArray(X509Certificate[]::new);
            this.names = names;
        }
        void verify(X509Certificate[] chain) throws CertificateException {
            if (chain == null || chain.length == 0) throw new CertificateException("Missing client certificate");
            var leaf = chain[0];
            try {
                if (leaf.getBasicConstraints() >= 0) throw new CertificateException("Client is a CA");
                var eku = leaf.getExtendedKeyUsage();
                if (eku != null && !eku.contains("1.3.6.1.5.5.7.3.2") && !eku.contains("2.5.29.37.0"))
                    throw new CertificateException("Client authentication EKU required");
                var ku = leaf.getKeyUsage();
                if (ku != null && !ku[0]) throw new CertificateException("Digital signature required");
                List<Object> cn = new ArrayList<>();
                for (var rdn : new LdapName(leaf.getSubjectX500Principal().getName()).getRdns()) {
                    var attr = rdn.toAttributes().get("CN");
                    if (attr != null) cn.addAll(Collections.list(attr.getAll()));
                }
                if (cn.size() != 1 || !(cn.get(0) instanceof String s) || !names.contains(s))
                    throw new CertificateException("Client CN denied");

                var selector = new X509CertSelector();
                selector.setCertificate(leaf);
                var params = new PKIXBuilderParameters(anchors, selector);
                params.setRevocationEnabled(false);
                params.addCertStore(CertStore.getInstance("Collection", new CollectionCertStoreParameters(Arrays.asList(chain))));
                // A path need only have been valid at some common instant. PKIX still checks CA constraints and signatures.
                var dates = new LinkedHashSet<Date>();
                dates.add(new Date());
                for (var cert : chain) dates.add(cert.getNotBefore());
                var builder = CertPathBuilder.getInstance("PKIX");
                CertPathBuilderException last = null;
                for (Date date : dates) {
                    if (date.before(leaf.getNotBefore()) || date.after(leaf.getNotAfter())) continue;
                    params.setDate(date);
                    try { builder.build(params); return; }
                    catch (CertPathBuilderException ex) { last = ex; }
                }
                throw new CertificateException("Untrusted client chain", last);
            } catch (CertificateException e) { throw new CertificateException(e.getMessage() + details(leaf), e.getCause()); }
            catch (Exception e) { throw new CertificateException("Invalid client certificate" + details(leaf), e); }
        }
        /** Appended to rejection messages so the console shows which certificate was refused. */
        static String details(X509Certificate c) {
            return " [subject=" + c.getSubjectX500Principal() + "; issuer=" + c.getIssuerX500Principal() +
                    "; serial=" + c.getSerialNumber().toString(16) + "; notAfter=" + c.getNotAfter().toInstant() + "]";
        }
        public X509Certificate[] getAcceptedIssuers() { return issuers.clone(); }
        public void checkClientTrusted(X509Certificate[] c, String a) throws CertificateException { verify(c); }
        public void checkClientTrusted(X509Certificate[] c, String a, Socket s) throws CertificateException { verify(c); }
        public void checkClientTrusted(X509Certificate[] c, String a, SSLEngine e) throws CertificateException { verify(c); }
        public void checkServerTrusted(X509Certificate[] c, String a) throws CertificateException { throw new CertificateException("Client-only trust manager"); }
        public void checkServerTrusted(X509Certificate[] c, String a, Socket s) throws CertificateException { checkServerTrusted(c,a); }
        public void checkServerTrusted(X509Certificate[] c, String a, SSLEngine e) throws CertificateException { checkServerTrusted(c,a); }
    }
}
