package cn.keevol.keenotes.mobilefx;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Comparator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class SyncTlsSecurityTest {
    private static final char[] STORE_PASSWORD = "changeit".toCharArray();
    private Path tempDir;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("keenotes-tls-test");
    }

    @After
    public void tearDown() throws Exception {
        if (tempDir != null && Files.exists(tempDir)) {
            try (var walk = Files.walk(tempDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (Exception ignored) {
                    }
                });
            }
        }
    }

    @Test
    public void apiClientRejectsSelfSignedCertificateWithoutSendingToken() throws Exception {
        KeyStore ks = generateKeyStore("selfsigned", "CN=127.0.0.1", "SAN=ip:127.0.0.1");
        AtomicInteger hits = new AtomicInteger();
        HttpsServer server = startHttpsServer(ks, exchange -> {
            hits.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        OkHttpClient client = ApiServiceV2.createDefaultHttpClient();
        try {
            Request req = new Request.Builder()
                    .url("https://127.0.0.1:" + server.getAddress().getPort() + "/notes")
                    .header("Authorization", "Bearer SECRET-TOKEN")
                    .post(RequestBody.create("{}", MediaType.get("application/json")))
                    .build();
            assertThrows(SSLException.class, () -> {
                try (Response ignored = client.newCall(req).execute()) {
                    fail("Self-signed certificate must be rejected");
                }
            });
            assertEquals("Server must not receive request or bearer token", 0, hits.get());
        } finally {
            shutdownClient(client);
            server.stop(0);
        }
    }

    @Test
    public void apiClientRejectsWrongHostnameCertificateWithoutSendingToken() throws Exception {
        KeyStore ks = generateKeyStore("wronghost", "CN=wrong.example", "SAN=dns:wrong.example");
        AtomicInteger hits = new AtomicInteger();
        HttpsServer server = startHttpsServer(ks, exchange -> {
            hits.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        OkHttpClient baseClient = ApiServiceV2.createDefaultHttpClient();
        // Trust the test cert chain, but keep ApiServiceV2's exact hostnameVerifier intact.
        OkHttpClient client = withTrustedKeyStoreKeepingHostnameVerifier(baseClient, ks);
        try {
            Request req = new Request.Builder()
                    .url("https://127.0.0.1:" + server.getAddress().getPort() + "/notes")
                    .header("Authorization", "Bearer SECRET-TOKEN")
                    .post(RequestBody.create("{}", MediaType.get("application/json")))
                    .build();
            assertThrows(SSLPeerUnverifiedException.class, () -> {
                try (Response ignored = client.newCall(req).execute()) {
                    fail("Wrong hostname certificate must be rejected");
                }
            });
            assertEquals("Server must not receive request or bearer token", 0, hits.get());
        } finally {
            shutdownClient(client);
            shutdownClient(baseClient);
            server.stop(0);
        }
    }

    @Test
    public void apiClientBlocksHttpsToHttpDowngradeRedirect() throws Exception {
        KeyStore ks = generateKeyStore("selfsigned", "CN=127.0.0.1", "SAN=ip:127.0.0.1");
        AtomicInteger plaintextHits = new AtomicInteger();
        HttpServer plainServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        plainServer.createContext("/steal", exchange -> {
            plaintextHits.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        plainServer.start();

        String redirectTarget = "http://127.0.0.1:" + plainServer.getAddress().getPort() + "/steal";
        HttpsServer httpsServer = startHttpsServer(ks, exchange -> {
            exchange.getResponseHeaders().add("Location", redirectTarget);
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        OkHttpClient baseClient = ApiServiceV2.createDefaultHttpClient();
        assertFalse("followSslRedirects must be disabled", baseClient.followSslRedirects());
        OkHttpClient client = withTrustedKeyStoreKeepingHostnameVerifier(baseClient, ks);
        try {
            Request req = new Request.Builder()
                    .url("https://127.0.0.1:" + httpsServer.getAddress().getPort() + "/notes")
                    .header("Authorization", "Bearer SECRET-TOKEN")
                    .post(RequestBody.create("{}", MediaType.get("application/json")))
                    .build();
            try (Response response = client.newCall(req).execute()) {
                assertEquals(302, response.code());
            }
            assertEquals("Must not follow HTTPS -> HTTP downgrade redirect", 0, plaintextHits.get());
        } finally {
            shutdownClient(client);
            shutdownClient(baseClient);
            httpsServer.stop(0);
            plainServer.stop(0);
        }
    }

    @Test
    public void webSocketClientRejectsSelfSignedCertificateWithoutSendingToken() throws Exception {
        KeyStore ks = generateKeyStore("ws-selfsigned", "CN=127.0.0.1", "SAN=ip:127.0.0.1");
        AtomicInteger hits = new AtomicInteger();
        HttpsServer server = startHttpsServer(ks, exchange -> {
            hits.incrementAndGet();
            exchange.sendResponseHeaders(101, -1);
            exchange.close();
        });
        OkHttpClient client = WebSocketClientService.createDefaultHttpClient();
        assertFalse("WebSocket followSslRedirects must be disabled", client.followSslRedirects());
        try {
            Throwable failure = connectWebSocketExpectFailure(client, server.getAddress().getPort());
            assertTrue("Expected SSLException, got: " + failure, failure instanceof SSLException);
            assertEquals("Server must not receive WS upgrade or bearer token", 0, hits.get());
        } finally {
            shutdownClient(client);
            server.stop(0);
        }
    }

    @Test
    public void webSocketClientRejectsWrongHostnameCertificateWithoutSendingToken() throws Exception {
        KeyStore ks = generateKeyStore("ws-wronghost", "CN=wrong.example", "SAN=dns:wrong.example");
        AtomicInteger hits = new AtomicInteger();
        HttpsServer server = startHttpsServer(ks, exchange -> {
            hits.incrementAndGet();
            exchange.sendResponseHeaders(101, -1);
            exchange.close();
        });
        OkHttpClient baseClient = WebSocketClientService.createDefaultHttpClient();
        OkHttpClient client = withTrustedKeyStoreKeepingHostnameVerifier(baseClient, ks);
        try {
            Throwable failure = connectWebSocketExpectFailure(client, server.getAddress().getPort());
            assertTrue("Expected SSLPeerUnverifiedException, got: " + failure,
                    failure instanceof SSLPeerUnverifiedException);
            assertEquals("Server must not receive WS upgrade or bearer token", 0, hits.get());
        } finally {
            shutdownClient(client);
            shutdownClient(baseClient);
            server.stop(0);
        }
    }

    private Throwable connectWebSocketExpectFailure(OkHttpClient client, int port) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Throwable> failureRef = new AtomicReference<>();
        Request req = new Request.Builder()
                .url("wss://127.0.0.1:" + port + "/ws")
                .header("Origin", "https://127.0.0.1")
                .header("Authorization", "Bearer SECRET-TOKEN")
                .build();
        client.newWebSocket(req, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                webSocket.close(1000, "unexpected");
                latch.countDown();
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                failureRef.set(t);
                latch.countDown();
            }
        });
        assertTrue("WebSocket failure callback timed out", latch.await(5, TimeUnit.SECONDS));
        assertNotNull("Expected WebSocket TLS failure", failureRef.get());
        return failureRef.get();
    }

    private KeyStore generateKeyStore(String alias, String dname, String ext) throws Exception {
        Path keystorePath = tempDir.resolve(alias + ".p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process proc = new ProcessBuilder(
                keytool, "-genkeypair",
                "-alias", alias,
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "1",
                "-storetype", "PKCS12",
                "-keystore", keystorePath.toString(),
                "-storepass", new String(STORE_PASSWORD),
                "-keypass", new String(STORE_PASSWORD),
                "-dname", dname,
                "-ext", ext
        ).redirectErrorStream(true).start();
        String output = new String(proc.getInputStream().readAllBytes());
        assertEquals("keytool failed: " + output, 0, proc.waitFor());

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystorePath)) {
            ks.load(in, STORE_PASSWORD);
        }
        return ks;
    }

    private HttpsServer startHttpsServer(KeyStore ks, com.sun.net.httpserver.HttpHandler handler) throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, STORE_PASSWORD);
        SSLContext serverContext = SSLContext.getInstance("TLS");
        serverContext.init(kmf.getKeyManagers(), null, null);

        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serverContext));
        server.createContext("/", handler);
        server.start();
        return server;
    }

    private OkHttpClient withTrustedKeyStoreKeepingHostnameVerifier(OkHttpClient base, KeyStore trusted) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trusted);
        X509TrustManager tm = null;
        for (TrustManager candidate : tmf.getTrustManagers()) {
            if (candidate instanceof X509TrustManager x509) {
                tm = x509;
                break;
            }
        }
        assertNotNull(tm);
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, new TrustManager[]{tm}, null);
        return base.newBuilder()
                .sslSocketFactory(sslContext.getSocketFactory(), tm)
                .build();
    }

    private void shutdownClient(OkHttpClient client) {
        client.dispatcher().executorService().shutdownNow();
        client.connectionPool().evictAll();
    }
}
