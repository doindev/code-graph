package io.doindev.codegraph.dba;

import java.io.ByteArrayInputStream;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.*;
import javax.net.ssl.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;

/**
 * Looks up published versions by reading {@code maven-metadata.xml} over HTTPS from the public
 * repository, or from the first {@code settings.xml} mirror that covers {@code central}. Honors the
 * settings.xml proxy (without credentials), JVM/system proxies, the configured CA PEM and the
 * explicit insecure-TLS choice. Any failure falls back to installed Maven in {@link DriverBundles}.
 */
final class MavenRepositoryVersions {
    static final String CENTRAL = "https://repo1.maven.org/maven2/";
    private MavenRepositoryVersions() {}

    record Lookup(List<String> versions, String repository) {}

    static Lookup fetch(String group, String artifact, DriverDownloadConfig config) throws Exception {
        Path settingsXml = config.settings() != null ? config.settings() : Path.of(System.getProperty("user.home"), ".m2", "settings.xml");
        Settings settings = Settings.read(settingsXml);
        String base = settings.mirror != null ? settings.mirror : CENTRAL;
        if (!base.endsWith("/")) base += "/";
        URI uri = URI.create(base + group.replace('.', '/') + "/" + artifact + "/maven-metadata.xml");
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL);
        if (settings.proxy != null) builder.proxy(ProxySelector.of(settings.proxy));
        else builder.proxy(ProxySelector.getDefault());
        if (uri.getScheme().equals("https")) builder.sslContext(sslContext(config));
        try (HttpClient client = builder.build()) {
            HttpResponse<byte[]> response = client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20))
                    .header("User-Agent", "code-graph-dba driver lookup").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) throw new java.io.IOException("HTTP " + response.statusCode() + " from " + uri);
            if (response.body().length > 4 << 20) throw new java.io.IOException("maven-metadata.xml exceeds 4 MiB");
            return new Lookup(versions(response.body()), base);
        }
    }

    static List<String> versions(byte[] xml) throws Exception {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        NodeList nodes = factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml)).getElementsByTagName("version");
        List<String> out = new ArrayList<>();
        for (int i = 0; i < nodes.getLength() && out.size() < 10000; i++) {
            String v = nodes.item(i).getTextContent().strip();
            if (v.matches("[A-Za-z0-9_.-]{1,180}")) out.add(v);
        }
        if (out.isEmpty()) throw new java.io.IOException("maven-metadata.xml lists no versions");
        // Metadata lists versions oldest-first; order by Maven semantics to be safe.
        out.sort(Comparator.comparing(org.apache.maven.artifact.versioning.ComparableVersion::new));
        return out;
    }

    static SSLContext sslContext(DriverDownloadConfig config) throws Exception {
        if (config.insecureTls()) {
            TrustManager trustAll = new X509TrustManager() {
                public void checkClientTrusted(X509Certificate[] chain, String auth) {}
                public void checkServerTrusted(X509Certificate[] chain, String auth) {}
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            };
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[] {trustAll}, null);
            return context;
        }
        return config.certPem() != null ? EmbeddedMavenTls.context(config.certPem()) : SSLContext.getDefault();
    }

    /** The subset of settings.xml that affects anonymous metadata lookups. Credentials are never read. */
    record Settings(String mirror, InetSocketAddress proxy) {
        static Settings read(Path file) {
            try {
                if (!Files.isRegularFile(file) || Files.size(file) > 1 << 20) return new Settings(null, null);
                var factory = DocumentBuilderFactory.newInstance();
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD, "");
                factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
                var builder = factory.newDocumentBuilder();
                builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler());
                Document doc = builder.parse(file.toFile());
                String mirror = null;
                NodeList mirrors = doc.getElementsByTagName("mirror");
                for (int i = 0; i < mirrors.getLength() && mirror == null; i++) {
                    Element m = (Element) mirrors.item(i);
                    String of = text(m, "mirrorOf"), url = text(m, "url");
                    if (url != null && of != null && Arrays.stream(of.split(",")).map(String::strip)
                            .anyMatch(x -> x.equals("*") || x.equals("central") || x.equals("external:*"))) mirror = url;
                }
                InetSocketAddress proxy = null;
                NodeList proxies = doc.getElementsByTagName("proxy");
                for (int i = 0; i < proxies.getLength() && proxy == null; i++) {
                    Element p = (Element) proxies.item(i);
                    if ("false".equalsIgnoreCase(text(p, "active"))) continue;
                    String host = text(p, "host"), port = text(p, "port");
                    if (host != null && !host.isBlank()) proxy = InetSocketAddress.createUnresolved(host.strip(), port == null ? 8080 : Integer.parseInt(port.strip()));
                }
                return new Settings(mirror, proxy);
            } catch (Exception unreadable) {
                return new Settings(null, null);
            }
        }
        private static String text(Element parent, String tag) {
            NodeList n = parent.getElementsByTagName(tag);
            return n.getLength() == 0 ? null : n.item(0).getTextContent();
        }
    }
}
