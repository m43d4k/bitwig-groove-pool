package groovepool;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import com.bitwig.extension.controller.ControllerExtension;
import com.bitwig.extension.controller.api.ControllerHost;

final class GroovePoolExtension extends ControllerExtension {
    private final ControllerHost host;
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private LauncherEditing editing;
    private LoopbackBridge bridge;
    private LoopbackBridge.Peer lastPeer;
    private LauncherEditing.Status lastStatus;
    private boolean handling;
    private volatile boolean stopped;

    GroovePoolExtension(GroovePoolDefinition definition, ControllerHost host) {
        super(definition, host);
        this.host = host;
    }

    @Override
    public void init() {
        editing = new LauncherEditing(host);
        try {
            var directory = Path.of(System.getProperty("user.home"), "Library", "Caches", "local.bitwig.groovepool");
            bridge = new LoopbackBridge(LoopbackBridge.PORT, directory, this::scheduleDrain);
            bridge.start();
        } catch (IOException error) {
            if (bridge != null) {
                bridge.close();
            }
            throw new IllegalStateException("Cannot start Groove Pool's local connection on port " + LoopbackBridge.PORT, error);
        }
        editing.observeStatus(() -> {
            if (bridge.peer() != null) {
                scheduleDrain();
            }
        });
    }

    private void scheduleDrain() {
        if (!stopped && scheduled.compareAndSet(false, true)) {
            // scheduleTask hands work to Bitwig's controller thread. No task is armed while idle.
            host.scheduleTask(this::drain, 0);
        }
    }

    private void drain() {
        scheduled.set(false);
        if (stopped) {
            return;
        }
        var peer = bridge.peer();
        publishStatus(peer);
        if (handling || peer == null) {
            return;
        }
        var command = peer.nextCommand();
        if (command == null) {
            return;
        }
        handling = true;
        var reply = new CompletableFuture<Object>();
        reply.whenComplete((result, error) -> {
            handling = false;
            var connected = bridge.peer();
            publishStatus(connected);
            String message = error == null ? null : error.getMessage();
            if (error != null && message == null) {
                message = "Bitwig could not finish the request.";
            }
            peer.send(LoopbackBridge.Message.reply(command.id(), result, message));
            if (connected != null && connected.hasCommands()) {
                scheduleDrain();
            }
        });
        editing.handle(command.request(), reply);
    }

    private void publishStatus(LoopbackBridge.Peer peer) {
        if (peer == null) {
            return;
        }
        var status = editing.status();
        if (peer != lastPeer || !status.equals(lastStatus)) {
            lastPeer = peer;
            lastStatus = status;
            peer.send(LoopbackBridge.Message.event(status));
        }
    }

    @Override public void flush() {}

    @Override
    public void exit() {
        stopped = true;
        if (bridge != null) {
            bridge.close();
        }
    }
}
