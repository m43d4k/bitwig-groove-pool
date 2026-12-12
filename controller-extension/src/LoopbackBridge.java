package groovepool;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;

import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;

final class LoopbackBridge implements AutoCloseable {
    static final int PORT = 49742;
    private static final int MAX_BYTES = 8 * 1024 * 1024;

    record Command(long id, String action, String token, String groove, List<LauncherEditing.Edit> notes) {
        LauncherEditing.Request request() { return new LauncherEditing.Request(action, token, groove, notes); }
    }

    record Message(Long id, Object result, String error, LauncherEditing.Status status) {
        static Message event(LauncherEditing.Status status) { return new Message(null, null, null, status); }
        static Message reply(long id, Object result, String error) { return new Message(id, result, error, null); }
    }

    private final ServerSocket server = new ServerSocket();
    private final Gson gson = new Gson();
    private final Path readyFile;
    private final String generation = UUID.randomUUID().toString();
    private final Runnable onInput;
    private volatile Peer peer;
    private volatile boolean closed;
    private boolean announced;

    LoopbackBridge(int port, Path directory, Runnable onInput) throws IOException {
        readyFile = directory.resolve("bridge-v2");
        this.onInput = onInput;
        try {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress("127.0.0.1", port));
        } catch (IOException error) {
            server.close();
            throw error;
        }
    }

    void start() throws IOException {
        Files.createDirectories(readyFile.getParent());
        var temporary = Files.createTempFile(readyFile.getParent(), ".bridge-", ".tmp");
        try {
            Files.writeString(temporary, generation);
            Files.move(temporary, readyFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            announced = true;
        } finally {
            Files.deleteIfExists(temporary);
        }
        Thread.ofVirtual().name("groove-pool-accept").start(this::accept);
    }

    Peer peer() {
        var current = peer;
        return current != null && !current.socket.isClosed() ? current : null;
    }
    int port() { return server.getLocalPort(); }

    private void accept() {
        try {
            while (!closed) {
                Socket socket = server.accept();
                try {
                    attach(socket);
                } catch (IOException error) {
                    socket.close();
                }
            }
        } catch (IOException error) {
            if (!closed) {
                close();
            }
        }
    }

    private synchronized void attach(Socket socket) throws IOException {
        if (closed) {
            socket.close();
            return;
        }
        socket.setTcpNoDelay(true);
        var connected = new Peer(socket);
        // An idle dead client must not prevent a new app instance from connecting.
        if (peer != null) {
            peer.close();
        }
        peer = connected;
        connected.start();
        onInput.run();
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (peer != null) {
            peer.close();
        }
        try {
            server.close();
            if (announced && generation.equals(Files.readString(readyFile))) {
                Files.deleteIfExists(readyFile);
            }
        } catch (IOException ignored) {
            // A stale marker is superseded the next time the extension starts.
        }
    }

    final class Peer {
        private final Socket socket;
        private final ArrayBlockingQueue<Command> commands = new ArrayBlockingQueue<>(16);
        private final ArrayBlockingQueue<Message> outgoing = new ArrayBlockingQueue<>(32);
        private final Thread writer = Thread.ofVirtual().name("groove-pool-send").unstarted(this::write);

        private Peer(Socket socket) { this.socket = socket; }

        private void start() {
            writer.start();
            Thread.ofVirtual().name("groove-pool-receive").start(this::read);
        }

        Command nextCommand() { return commands.poll(); }
        boolean hasCommands() { return !commands.isEmpty(); }

        void send(Message message) {
            if (!socket.isClosed() && !outgoing.offer(message)) {
                close();
            }
        }

        private void read() {
            try (var input = new DataInputStream(socket.getInputStream())) {
                while (!socket.isClosed()) {
                    int length = input.readInt();
                    if (length <= 0 || length > MAX_BYTES) {
                        return;
                    }
                    byte[] bytes = input.readNBytes(length);
                    if (bytes.length != length) {
                        return;
                    }
                    var command = gson.fromJson(new String(bytes, StandardCharsets.UTF_8), Command.class);
                    if (command == null || command.id() <= 0 || command.action() == null || !commands.offer(command)) {
                        return;
                    }
                    onInput.run();
                }
            } catch (EOFException ignored) {
                // The client closed its end of the connection.
            } catch (IOException | JsonSyntaxException ignored) {
                // The socket is unusable after an incomplete or invalid message.
            } finally {
                close();
            }
        }

        private void write() {
            try (var output = new DataOutputStream(socket.getOutputStream())) {
                while (!socket.isClosed()) {
                    byte[] data = gson.toJson(outgoing.take()).getBytes(StandardCharsets.UTF_8);
                    if (data.length == 0 || data.length > MAX_BYTES) {
                        return;
                    }
                    output.writeInt(data.length);
                    output.write(data);
                }
            } catch (IOException ignored) {
                // Disconnecting wakes the receiver too.
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            } finally {
                close();
            }
        }

        private void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // There is nothing left to send on this connection.
            }
            commands.clear();
            outgoing.clear();
            writer.interrupt();
        }
    }
}
