package cn.keevol.keenotes.mcp;

import cn.keevol.keenotes.mobilefx.ServiceManager;
import cn.keevol.keenotes.mobilefx.SettingsService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Main and AIView call start/restart from background workers. */
public final class SimpleMcpServer {
    private static Listener active;
    private static boolean exiting;

    public static synchronized boolean start() {
        if (exiting) return false;
        if (active != null) return true;
        SettingsService settings = SettingsService.getInstance();
        if (!settings.isMcpServerEnabled()) return false;
        int port = settings.getMcpServerPort();
        try {
            active = listen(port, new AddNoteTool(ServiceManager.getInstance().getApiService()));
            System.out.println("MCP endpoint: http://localhost:" + port + "/mcp");
            return true;
        } catch (IOException | RuntimeException e) {
            System.err.println("Cannot start MCP server on port " + port + ": " + e.getClass().getSimpleName());
            return false;
        }
    }

    static Listener listen(int port, AddNoteTool tool) throws IOException {
        var transport = new StreamableHttpMcpServerTransport(tool, new ObjectMapper(), "keenotes-mcp-server", "1.0.0");
        var address = new InetSocketAddress("localhost", port);
        if (address.isUnresolved() || !address.getAddress().isLoopbackAddress()) {
            throw new IOException("Expected loopback address");
        }
        HttpServer server = HttpServer.create(address, 0);
        Listener listener = new Listener(server, Executors.newVirtualThreadPerTaskExecutor());
        try {
            server.setExecutor(listener.executor());
            server.createContext("/mcp", transport);
            server.start();
            return listener;
        } catch (RuntimeException e) {
            listener.close();
            throw e;
        }
    }

    record Listener(HttpServer server, ExecutorService executor) implements AutoCloseable {
        @Override
        public void close() {
            try {
                server.stop(0);
            } finally {
                executor.shutdownNow();
            }
        }
    }

    public static synchronized void stop() {
        if (active != null) {
            active.close();
            active = null;
        }
    }

    public static synchronized boolean restart() {
        stop();
        return start();
    }

    // A queued settings restart must not reopen the port after Application.stop().
    public static synchronized void shutdown() {
        exiting = true;
        stop();
    }
}
