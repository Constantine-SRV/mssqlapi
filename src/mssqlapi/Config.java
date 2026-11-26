package mssqlapi;

import java.net.*;
import java.nio.file.*;
import java.util.*;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.XMLConstants;
import org.w3c.dom.*;

record Config(Path directory, int port, Element tls, Set<InetAddress> ips, Set<String> names,
              int workers, int backlog, int queue, int queryTimeout, int maxChars, String jdbc, Path driverJar, Path authDll, Map<String,String> routes) {
    static List<Element> children(Element e, String tag) {
        List<Element> list = new ArrayList<>();
        for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element child && child.getTagName().equals(tag)) list.add(child);
        return list;
    }
    static Element one(Element e, String tag) {
        var list = children(e, tag);
        if (list.size() != 1) throw new IllegalArgumentException("Expected one " + tag);
        return list.get(0);
    }
    static String required(String value, String label) {
        if (value.isBlank()) throw new IllegalArgumentException("Missing " + label);
        return value.strip();
    }
    static int positive(Element e, String name) {
        int value = Integer.parseInt(e.getAttribute(name));
        if (value < 1) throw new IllegalArgumentException("Expected positive " + name);
        return value;
    }
    static Config read(Path file) throws Exception {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        var root = factory.newDocumentBuilder().parse(file.toFile()).getDocumentElement();
        if (!root.getTagName().equals("mssqlapi")) throw new IllegalArgumentException("Expected mssqlapi");
        int port = Integer.parseInt(root.getAttribute("port"));
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid port");
        var clients = one(root, "clients");
        Set<InetAddress> ips = new HashSet<>();
        for (var e : children(clients, "ip")) {
            String ip = e.getTextContent().strip();
            if (!(ip.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}") ||
                  (ip.contains(":") && ip.matches("[0-9a-fA-F:.]+")))) throw new IllegalArgumentException("Invalid IP: " + ip);
            ips.add(InetAddress.getByName(ip));
        }
        Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (var e : children(clients, "cn")) names.add(required(e.getTextContent(), "cn"));
        Map<String,String> routes = new HashMap<>();
        for (var e : children(one(root,"endpoints"), "endpoint")) {
            String path = e.getAttribute("path");
            if (!path.matches("/[A-Za-z0-9_/-]+") || routes.put(path, required(e.getTextContent(),"SQL")) != null)
                throw new IllegalArgumentException("Invalid or duplicate route: " + path);
        }
        if (names.isEmpty() || ips.isEmpty() || routes.isEmpty()) throw new IllegalArgumentException("Empty clients/endpoints");
        var db = one(root, "database");
        String host = db.getAttribute("host");
        int dbPort = Integer.parseInt(db.getAttribute("port"));
        String name = required(db.getAttribute("name"), "database name");
        if (!host.matches("[a-zA-Z0-9.-]+") || dbPort < 1 || dbPort > 65535)
            throw new IllegalArgumentException("Invalid database host or port");
        var limits = one(root, "limits");
        String url = "jdbc:sqlserver://" + host + ":" + dbPort + ";databaseName={" + name.replace("}", "}}") +
            "};integratedSecurity=true;authenticationScheme=NativeAuthentication;encrypt=false;loginTimeout=" +
            positive(limits,"loginSeconds") + ";socketTimeout=" + positive(limits,"socketMillis");
        var directory = file.toAbsolutePath().getParent();
        return new Config(directory, port, one(root,"tls"), ips, names,
                positive(limits,"workers"), positive(limits,"backlog"), positive(limits,"queue"),
                positive(limits,"querySeconds"), positive(limits,"maxJsonChars"), url,
                directory.resolve(required(db.getAttribute("driverJar"), "database driverJar")),
                directory.resolve(required(db.getAttribute("authDll"), "database authDll")), routes);
    }
}
