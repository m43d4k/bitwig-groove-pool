package groovepool;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;

import com.bitwig.extension.controller.ControllerExtension;
import com.bitwig.extension.controller.api.ControllerHost;
import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

final class GroovePoolExtension extends ControllerExtension {
    private static final int PORT = 49742;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private final ControllerHost host;
    private final Gson gson = new Gson();
    private final ConcurrentLinkedQueue<Runnable> requests = new ConcurrentLinkedQueue<>();
    private HttpServer server;
    private LauncherEditing editing;

    GroovePoolExtension(GroovePoolDefinition definition, ControllerHost host) {
        super(definition, host);
        this.host = host;
    }

    @Override
    public void init() {
        editing = new LauncherEditing(host);
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 0);
            server.createContext("/edit", this::handle);
            server.start();
        } catch (IOException error) {
            throw new IllegalStateException("Cannot open Groove Pool's local port " + PORT, error);
        }
        pollRequests();
    }

    private void pollRequests() {
        var request = requests.poll();
        if (request != null) {
            request.run();
        }
        host.scheduleTask(this::pollRequests, 20);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!exchange.getRequestMethod().equals("POST")
                    || !"application/json".equalsIgnoreCase(exchange.getRequestHeaders().getFirst("Content-Type"))
                    || !exchange.getRequestURI().getPath().equals("/edit")) {
                send(exchange, 400, new Failure("Expected a JSON edit request."));
                return;
            }
            var payload = exchange.getRequestBody().readNBytes(MAX_BYTES + 1);
            if (payload.length > MAX_BYTES) {
                send(exchange, 413, new Failure("The edit request is too large."));
                return;
            }
            LauncherEditing.Request request;
            try {
                request = gson.fromJson(new String(payload, StandardCharsets.UTF_8), LauncherEditing.Request.class);
                if (request == null || request.action() == null) {
                    throw new JsonSyntaxException("Missing action");
                }
            } catch (JsonSyntaxException error) {
                send(exchange, 400, new Failure("Invalid edit request."));
                return;
            }
            var reply = new CompletableFuture<Object>();
            requests.add(() -> editing.handle(request, reply));
            try {
                send(exchange, 200, reply.get());
            } catch (ExecutionException error) {
                send(exchange, 409, new Failure(error.getCause().getMessage()));
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void send(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] data = gson.toJson(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, data.length);
        exchange.getResponseBody().write(data);
    }

    @Override public void flush() {}

    @Override
    public void exit() {
        if (server != null) {
            server.stop(0);
        }
    }

    private record Failure(String error) {}
}
