package fr.farmvivi.fluxcord.core.health;

import fr.farmvivi.fluxcord.core.metrics.PrometheusMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Very small HTTP server exposing /healthz, /readyz, /version
 */
public class HealthServer {
    private static final Logger logger = LoggerFactory.getLogger(HealthServer.class);

    private final int port;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean ready = new AtomicBoolean(false);
    private volatile String version = "unknown";
    private volatile PrometheusMetrics metrics;
    private ServerSocket serverSocket;
    private ExecutorService executor;

    public HealthServer(int port) {
        this.port = port;
    }

    private static String parsePath(String requestLine) {
        // format: GET /path HTTP/1.1
        String[] parts = requestLine.split(" ");
        return parts.length >= 2 ? parts[1] : "/";
    }

    private static void writeResponse(OutputStream out, int status, String body) throws IOException {
        writeResponse(out, status, "text/plain; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeResponse(OutputStream out, int status, String contentType, byte[] payload)
            throws IOException {
        String head = "HTTP/1.1 " + status + "\r\n" +
                "Content-Type: " + contentType + "\r\n" +
                "Content-Length: " + payload.length + "\r\n" +
                "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(payload);
        out.flush();
    }

    public void start() throws IOException {
        if (running.get()) return;
        // SO_REUSEADDR before binding, which `new ServerSocket(port)` cannot do because it binds in the
        // constructor. Without it a rebind fails with "Address already in use" whenever sockets from earlier
        // clients are still in TIME_WAIT on this port - and this port is probed every few seconds by the
        // kubelet, so after a quick restart there are always some. The health server would then fail to
        // start, /healthz would never answer, and the kubelet would restart the container again.
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(port));
        executor = Executors.newCachedThreadPool();
        running.set(true);
        executor.submit(() -> {
            logger.info("Health server listening on {}", port);
            while (running.get()) {
                try {
                    Socket client = serverSocket.accept();
                    executor.submit(() -> handle(client));
                } catch (IOException e) {
                    if (running.get()) {
                        logger.debug("Health server accept error: {}", e.getMessage());
                    }
                }
            }
        });
    }

    public void stop() {
        running.set(false);
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException e) {
            logger.debug("Error while closing health server socket: {}", e.getMessage());
        }
        if (executor != null) executor.shutdownNow();
        logger.info("Health server stopped");
    }

    /**
     * @return the port actually bound (useful when constructed with port 0), or -1 if not started
     */
    public int getPort() {
        return serverSocket != null ? serverSocket.getLocalPort() : -1;
    }

    public void setReady(boolean value) {
        this.ready.set(value);
    }

    public void setVersion(String v) {
        this.version = v;
    }

    /** @param metrics what {@code /metrics} answers with, or null for a 404 */
    public void setMetrics(PrometheusMetrics metrics) {
        this.metrics = metrics;
    }

    /** Reads the headers to their end, and keeps the only one that matters here. */
    private static String acceptHeader(BufferedReader in) throws IOException {
        String accept = null;
        for (String header = in.readLine(); header != null && !header.isEmpty(); header = in.readLine()) {
            if (header.regionMatches(true, 0, "Accept:", 0, 7)) {
                accept = header.substring(7).strip();
            }
        }
        return accept;
    }

    private void handle(Socket client) {
        try (client;
             BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
             OutputStream out = client.getOutputStream()) {
            String line = in.readLine();
            if (line == null) return;
            String path = parsePath(line);
            int status = 200;
            String body = "ok";
            if ("/healthz".equals(path)) {
                status = 200;
                body = "ok";
            } else if ("/readyz".equals(path)) {
                if (!ready.get()) {
                    status = 503;
                    body = "not-ready";
                }
            } else if ("/version".equals(path)) {
                body = version;
            } else if ("/metrics".equals(path) && metrics != null) {
                PrometheusMetrics.Page page = metrics.scrape(acceptHeader(in));
                writeResponse(out, 200, page.contentType(), page.body());
                return;
            } else {
                status = 404;
                body = "not-found";
            }
            writeResponse(out, status, body);
        } catch (Exception e) {
            logger.debug("Health request handling error: {}", e.getMessage());
        }
    }
}
