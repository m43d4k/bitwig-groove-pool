package groovepool;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

final class LoopbackBridgeTest {
    public static void main(String[] args) throws Exception {
        var directory = Files.createTempDirectory("groove-pool-connection-test-");
        var wake = new Semaphore(0);
        try (var bridge = new LoopbackBridge(0, directory, wake::release)) {
            bridge.start();
            UUID.fromString(Files.readString(directory.resolve("bridge-v2")));
            try (var client = new Socket("127.0.0.1", bridge.port())) {
                inputArrived(wake);
                var peer = bridge.peer();
                var input = new DataInputStream(client.getInputStream());
                var output = new DataOutputStream(client.getOutputStream());
                peer.send(LoopbackBridge.Message.event(new LauncherEditing.Status(true, "Clip A")));
                client.setSoTimeout(1000);
                check(read(input).getAsJsonObject("status").get("name").getAsString().equals("Clip A"), "Initial status missing");
                client.setSoTimeout(650);
                try {
                    input.readByte();
                    throw new AssertionError("Unexpected traffic while idle");
                } catch (SocketTimeoutException expected) {
                    check(wake.availablePermits() == 0, "Unexpected controller wake while idle");
                }
                peer.send(LoopbackBridge.Message.event(new LauncherEditing.Status(true, "Clip B")));
                var switched = read(input).getAsJsonObject("status");
                check(switched.get("name").getAsString().equals("Clip B"), "Status push missing");
                byte[] command = "{\"id\":1,\"action\":\"apply\",\"token\":\"A\",\"groove\":\"Swing\",\"notes\":[]}"
                        .getBytes(StandardCharsets.UTF_8);
                output.writeInt(command.length);
                output.write(command);
                inputArrived(wake);
                var request = peer.nextCommand().request();
                check(request.action().equals("apply") && request.token().equals("A") && request.groove().equals("Swing"),
                        "Apply request did not reach the controller queue");
                peer.send(LoopbackBridge.Message.reply(1, "ok", null));
                check(read(input).get("result").getAsString().equals("ok"), "Request reply missing");
            }
            try (var client = new Socket("127.0.0.1", bridge.port())) {
                inputArrived(wake);
                var peer = bridge.peer();
                peer.send(LoopbackBridge.Message.event(new LauncherEditing.Status(false, "")));
                client.setSoTimeout(1000);
                check(!read(new DataInputStream(client.getInputStream())).getAsJsonObject("status")
                        .get("selected").getAsBoolean(), "Initial status after reconnect missing");
            }
        } finally {
            check(!Files.exists(directory.resolve("bridge-v2")), "Readiness marker was not removed");
            Files.delete(directory);
        }
        System.out.println("Passed: connection, idle silence, status push, request wakeup, reply, reconnect");
    }

    private static JsonObject read(DataInputStream input) throws Exception {
        return JsonParser.parseString(new String(input.readNBytes(input.readInt()), StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static void inputArrived(Semaphore wake) throws InterruptedException {
        check(wake.tryAcquire(1, TimeUnit.SECONDS), "The controller was not notified");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
