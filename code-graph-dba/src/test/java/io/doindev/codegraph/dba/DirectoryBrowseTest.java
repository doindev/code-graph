package io.doindev.codegraph.dba;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** The repository picker lists folders through the server-supplied browser (the graph page's Add project listing). */
class DirectoryBrowseTest {
    @TempDir Path root;

    @Test void browseRequiresSessionAndReturnsTheSuppliedListing() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        try (var runtime = new DbaRuntime(new DbaConfig(root, 64L << 20, 2, 10, 5, 10), new DbaTest.MemoryVault());
             var client = java.net.http.HttpClient.newHttpClient()) {
            server.createContext("/", runtime::handle); server.start();
            String base = "http://localhost:" + server.getAddress().getPort();
            var login = DbaTest.request(client, base, "/api/dba/bootstrap", "POST", Profiles.JSON.createObjectNode(), null, null);
            String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];

            assertEquals(403, DbaTest.request(client, base, "/api/dba/browse", "GET", null, null, null).statusCode(), "A DBA browser session is required");
            var unavailable = DbaTest.request(client, base, "/api/dba/browse", "GET", null, cookie, null);
            assertEquals(404, unavailable.statusCode());
            assertTrue(unavailable.body().contains("type or paste"), unavailable.body());

            AtomicReference<String> asked = new AtomicReference<>("unset");
            runtime.directoryBrowser(path -> {
                asked.set(path);
                if ("missing".equals(path)) throw new IllegalArgumentException("not a directory: missing");
                var out = Profiles.JSON.createObjectNode().put("path", path == null ? "C:\\src" : path).put("parent", "C:\\");
                out.putArray("entries").addObject().put("name", "orders-app").put("path", "C:\\src\\orders-app").put("looksLikeRepo", true);
                return out;
            });
            var start = Profiles.JSON.readTree(DbaTest.request(client, base, "/api/dba/browse", "GET", null, cookie, null).body());
            assertNull(asked.get(), "No path means the picker's default start folder");
            assertEquals("C:\\src", start.path("path").asText());
            assertTrue(start.path("entries").get(0).path("looksLikeRepo").asBoolean());

            String folder = "C:\\src\\orders app";
            var listed = DbaTest.request(client, base, "/api/dba/browse?path=" + URLEncoder.encode(folder, StandardCharsets.UTF_8), "GET", null, cookie, null);
            assertEquals(200, listed.statusCode());
            assertEquals(folder, asked.get());

            var missing = DbaTest.request(client, base, "/api/dba/browse?path=missing", "GET", null, cookie, null);
            assertEquals(400, missing.statusCode());
            assertTrue(missing.body().contains("not a directory"), missing.body());
        } finally { server.stop(0); }
    }
}
