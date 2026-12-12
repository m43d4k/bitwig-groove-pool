package groovepool;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BiFunction;

import com.bitwig.extension.callback.NoteStepChangedCallback;
import com.bitwig.extension.controller.api.Clip;
import com.bitwig.extension.controller.api.ClipLauncherSlot;
import com.bitwig.extension.controller.api.ControllerHost;
import com.bitwig.extension.controller.api.CursorTrack;
import com.bitwig.extension.controller.api.NoteStep;
import com.bitwig.extension.controller.api.PinnableCursorClip;
import com.bitwig.extension.controller.api.SettableBeatTimeValue;
import com.bitwig.extension.controller.api.SettableBooleanValue;
import com.bitwig.extension.controller.api.StringValue;

final class LauncherEditingTest {
    public static void main(String[] args) {
        List<String> tests = args.length == 0
                ? List.of("velocity", "move", "fine-timing", "overlap", "cancel", "switch", "unpinned", "abandon", "partial",
                        "delayed", "unknown", "batching", "dependency", "windows")
                : List.of(args);
        for (String name : tests) {
            switch (name) {
                case "velocity" -> restoresAfterFailedRead(false);
                case "move" -> restoresAfterFailedRead(true);
                case "fine-timing" -> appliesAndRestores808Timing();
                case "overlap" -> preservesLengthsOfOverlappingNotes();
                case "cancel" -> retriesAnUnconfirmedCancel();
                case "switch" -> restoresAcrossWindowsAfterSwitch();
                case "unpinned" -> refusesToRestoreAnUnpinnedClip();
                case "abandon" -> endsAnUnpinnedEditWithoutWriting();
                case "partial" -> restoresAfterPartialBatch();
                case "delayed" -> waitsForDelayedWrites();
                case "unknown" -> doesNotOverwriteAnUnexpectedNote();
                case "batching" -> batchesIndependentChanges();
                case "dependency" -> separatesDependentMoves();
                case "windows" -> separatesWindows();
                default -> throw new IllegalArgumentException(name);
            }
            System.out.println("Passed: " + name);
        }
    }

    private static void restoresAfterFailedRead(boolean move) {
        var fixture = new Fixture(Map.of(new Cell(20, 60, 0), 96.0));
        String token = fixture.begin().token();
        fixture.failNextReadback = true;
        expectFailure(() -> fixture.preview(token, List.of(edit(move ? 28 : 20, 70))), "Injected readback failure");
        fixture.originalSlotSelected = false;
        fixture.request("cancel", token, null);
        fixture.checkNotes(Map.of(new Cell(20, 60, 0), 96.0));
    }

    private static void appliesAndRestores808Timing() {
        var fixture = new Fixture(Map.of());
        var original = new Cell((int) Math.round(1 / fixture.stepSize), 60, 0);
        fixture.notes.put(original, 96.0);
        String token = fixture.begin().token();

        double grooveStart = 0.9995637175324675;
        fixture.preview(token, List.of(new LauncherEditing.Edit(grooveStart, 96)));
        var preview = fixture.notes.keySet().iterator().next();
        check(preview.tick() < original.tick(), "The 808 groove must move the note ahead of the beat");
        check(Math.abs(preview.tick() * fixture.stepSize - grooveStart) < 0.00006,
                "The written position must retain the groove's fine timing");

        fixture.request("cancel", token, null);
        fixture.checkNotes(Map.of(original, 96.0));
    }

    private static void preservesLengthsOfOverlappingNotes() {
        var originals = Map.of(new Cell(0, 17, 0), 100.0, new Cell(9600, 17, 0), 100.0,
                new Cell(19200, 17, 0), 100.0, new Cell(28800, 17, 0), 100.0);
        var preview = Map.of(new Cell(0, 17, 0), 100.0, new Cell(9596, 17, 0), 100.0,
                new Cell(19193, 17, 0), 100.0, new Cell(28789, 17, 0), 100.0);
        var fixture = new Fixture(originals);
        originals.keySet().forEach(cell -> fixture.lengths.put(cell, 1.0));
        String token = fixture.begin().token();

        fixture.preview(token, List.of(edit(0, 100), edit(9596, 100), edit(19193, 100), edit(28789, 100)));
        fixture.checkNotes(preview);
        preview.keySet().forEach(cell -> check(fixture.length(cell) == 1, "Preview shortened a note at " + cell));

        fixture.request("cancel", token, null);
        fixture.checkNotes(originals);
        originals.keySet().forEach(cell -> check(fixture.length(cell) == 1, "Cancel shortened a note at " + cell));

        String retryToken = fixture.begin().token();
        fixture.throwOnWrite = fixture.writeCount + 7; // Fail when the first original length is restored.
        expectFailure(() -> fixture.preview(retryToken, List.of(edit(0, 100), edit(9596, 100), edit(19193, 100), edit(28789, 100))),
                "Injected write failure");
        expectFailure(() -> fixture.request("commit", retryToken, null),
                "Some note lengths still need to be restored. Retry Preview or use Cancel.");
        fixture.request("cancel", retryToken, null);
        fixture.checkNotes(originals);
        originals.keySet().forEach(cell -> check(fixture.length(cell) == 1, "Cancel did not restore length at " + cell));
    }

    private static void retriesAnUnconfirmedCancel() {
        var originals = Map.of(new Cell(20, 60, 0), 96.0);
        var fixture = new Fixture(originals);
        String token = fixture.begin().token();
        fixture.preview(token, List.of(edit(20, 70)));
        fixture.failNextReadback = true;
        expectFailure(() -> fixture.request("cancel", token, null), "Injected readback failure");
        fixture.request("cancel", token, null);
        fixture.checkNotes(originals);
    }

    private static void restoresAfterPartialBatch() {
        var originals = Map.of(new Cell(20, 60, 0), 96.0, new Cell(30, 61, 0), 94.0);
        var fixture = new Fixture(originals);
        String token = fixture.begin().token();
        fixture.throwOnWrite = 2;
        expectFailure(() -> fixture.preview(token, List.of(edit(28, 96), edit(38, 94))), "Injected write failure");
        fixture.flush();
        fixture.request("cancel", token, null);
        fixture.checkNotes(originals);
    }

    private static void waitsForDelayedWrites() {
        var fixture = new Fixture(Map.of(new Cell(20, 60, 0), 96.0));
        String token = fixture.begin().token();
        fixture.callbacksBeforeWrites = 2;
        fixture.preview(token, List.of(edit(20, 70)));
        fixture.checkNotes(Map.of(new Cell(20, 60, 0), 70.0));
        fixture.request("cancel", token, null);
        fixture.checkNotes(Map.of(new Cell(20, 60, 0), 96.0));
    }

    private static void doesNotOverwriteAnUnexpectedNote() {
        var cell = new Cell(20, 60, 0);
        var fixture = new Fixture(Map.of(cell, 96.0));
        String token = fixture.begin().token();
        fixture.failNextReadback = true;
        expectFailure(() -> fixture.preview(token, List.of(edit(20, 70))), "Injected readback failure");
        fixture.notes.put(cell, 83.0);
        expectFailure(() -> fixture.request("cancel", token, null),
                "Bitwig's last note changes could not be confirmed. The edit is still open.");
        fixture.checkNotes(Map.of(cell, 83.0));
        var status = (LauncherEditing.Status) fixture.request("status", null, null);
        check(token.equals(status.token()), "An unresolved edit must remain open");
    }

    private static void batchesIndependentChanges() {
        var original = new HashMap<Cell, Double>();
        var expected = new HashMap<Cell, Double>();
        var edits = new ArrayList<LauncherEditing.Edit>();
        for (int index = 0; index < 100; index++) {
            int tick = index * 10;
            original.put(new Cell(tick, 60, 0), 96.0);
            expected.put(new Cell(tick + 2, 60, 0), 70.0);
            edits.add(edit(tick + 2, 70));
        }
        var fixture = new Fixture(original);
        String token = fixture.begin().token();
        int before = fixture.scheduledCount;
        fixture.preview(token, edits);
        fixture.checkNotes(expected);
        check(fixture.scheduledCount - before <= 2, "100 independent moves and velocity writes require at most two waits");
        fixture.request("cancel", token, null);
        fixture.checkNotes(original);
    }

    private static void separatesDependentMoves() {
        var originals = Map.of(new Cell(20, 60, 0), 96.0, new Cell(30, 60, 0), 75.0);
        var fixture = new Fixture(originals);
        String token = fixture.begin().token();
        fixture.preview(token, List.of(edit(30, 96), edit(40, 75)));
        fixture.checkNotes(Map.of(new Cell(30, 60, 0), 96.0, new Cell(40, 60, 0), 75.0));
        fixture.request("cancel", token, null);
        fixture.checkNotes(originals);
    }

    private static void separatesWindows() {
        int edge = Fixture.GRID_WIDTH;
        var originals = Map.of(new Cell(20, 60, 0), 96.0,
                new Cell(edge - 8, 60, 0), 90.0, new Cell(edge + 24, 61, 0), 75.0);
        var fixture = new Fixture(originals);
        var snapshot = fixture.begin();
        check(snapshot.notes().size() == originals.size(), "Read all pages of the selected clip");
        fixture.preview(snapshot.token(), List.of(edit(30, 105), edit(edge + 2, 91), edit(edge + 34, 72)));
        fixture.checkNotes(Map.of(new Cell(30, 60, 0), 105.0,
                new Cell(edge + 2, 60, 0), 91.0, new Cell(edge + 34, 61, 0), 72.0));
        fixture.request("cancel", snapshot.token(), null);
        fixture.checkNotes(originals);
    }

    private static void restoresAcrossWindowsAfterSwitch() {
        int edge = Fixture.GRID_WIDTH;
        var originals = Map.of(new Cell(20, 60, 0), 96.0,
                new Cell(edge - 8, 60, 0), 90.0, new Cell(edge + 24, 61, 0), 75.0);
        var previews = List.of(edit(30, 105), edit(edge + 2, 91), edit(edge + 34, 72));
        var fixture = new Fixture(originals);
        String token = fixture.begin().token();
        fixture.preview(token, previews);

        fixture.originalSlotSelected = false;
        var switched = (LauncherEditing.Status) fixture.request("status", null, null);
        check(!switched.targetSelected() && switched.targetPinned(), "Switching clips must preserve the original pin");
        expectFailure(() -> fixture.preview(token, previews), "The original Launcher clip is no longer selected.");
        expectFailure(() -> fixture.request("commit", token, null), "The original Launcher clip is no longer selected.");
        var restored = (LauncherEditing.Status) fixture.request("cancel", token, null);
        fixture.checkNotes(originals);
        check(restored.selected() && restored.token() == null, "The next selected clip must be available after restoration");
    }

    private static void refusesToRestoreAnUnpinnedClip() {
        var cell = new Cell(20, 60, 0);
        var fixture = new Fixture(Map.of(cell, 96.0));
        String token = fixture.begin().token();
        fixture.preview(token, List.of(edit(20, 70)));

        fixture.originalSlotSelected = false;
        fixture.pinned = false;
        expectFailure(() -> fixture.request("cancel", token, null),
                "Bitwig no longer has the original Launcher clip pinned.");
        fixture.checkNotes(Map.of(cell, 70.0));
        var status = (LauncherEditing.Status) fixture.request("status", null, null);
        check(token.equals(status.token()) && !status.targetPinned(), "A failed restoration must report the lost pin and leave the edit open");
    }

    private static void endsAnUnpinnedEditWithoutWriting() {
        var cell = new Cell(20, 60, 0);
        var fixture = new Fixture(Map.of(cell, 96.0));
        String token = fixture.begin().token();
        fixture.preview(token, List.of(edit(20, 70)));
        int writes = fixture.writeCount;

        fixture.originalSlotSelected = false;
        expectFailure(() -> fixture.request("abandon", token, null),
                "The original Launcher clip is still pinned. Use Cancel to restore it.");
        fixture.pinned = false;
        expectFailure(() -> fixture.request("abandon", "wrong-token", null), "This edit session has ended.");
        var ended = (LauncherEditing.Status) fixture.request("abandon", token, null);
        check(ended.selected() && ended.token() == null, "The next selected clip must be available after ending the edit");
        check(fixture.writeCount == writes, "Ending without restoring must not write any notes");
        fixture.checkNotes(Map.of(cell, 70.0));

        fixture.originalSlotSelected = true;
        String nextToken = fixture.begin().token();
        check(!token.equals(nextToken), "A new preview must get a new edit token");
        fixture.preview(nextToken, List.of(edit(20, 85)));
        fixture.request("cancel", nextToken, null);
        fixture.checkNotes(Map.of(cell, 70.0));
    }

    private static LauncherEditing.Edit edit(int tick, double velocity) {
        return new LauncherEditing.Edit(tick / 9600.0, velocity);
    }

    private static void expectFailure(Runnable request, String message) {
        try {
            request.run();
        } catch (CompletionException error) {
            check(error.getCause().getMessage().equals(message), "Unexpected error: " + error.getCause());
            return;
        }
        throw new AssertionError("The request unexpectedly succeeded");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private record Cell(int tick, int pitch, int channel) {}

    private static final class Fixture {
        private static final int GRID_WIDTH = 40_960;
        private final Map<Cell, Double> notes;
        private final Map<Cell, Double> lengths = new HashMap<>();
        private final ArrayDeque<Runnable> scheduled = new ArrayDeque<>();
        private final ArrayDeque<Runnable> writes = new ArrayDeque<>();
        private final LauncherEditing editing;
        private NoteStepChangedCallback observer;
        private Set<Cell> visible = Set.of();
        private boolean originalSlotSelected = true;
        private boolean pinned;
        private boolean failNextReadback;
        private boolean failRead;
        private int scheduledCount;
        private int writeCount;
        private int throwOnWrite;
        private int callbacksBeforeWrites;
        private int viewStart;
        private double stepSize;

        Fixture(Map<Cell, Double> originals) {
            notes = new HashMap<>(originals);
            double clipLength = originals.keySet().stream().anyMatch(cell -> cell.tick() >= GRID_WIDTH) ? 8 : 4;
            var slot = proxy(ClipLauncherSlot.class, (method, args) -> switch (method.getName()) {
                case "isSelected" -> booleanValue(true);
                case "createEqualsValue" -> proxy(SettableBooleanValue.class,
                        (valueMethod, ignored) -> valueMethod.getName().equals("get") ? originalSlotSelected : null);
                case "name" -> proxy(StringValue.class, (nameMethod, ignored) ->
                        nameMethod.getName().equals("get") ? "Fixture" : null);
                default -> throw new AssertionError(method);
            });
            var selected = proxy(Clip.class, (method, args) -> switch (method.getName()) {
                case "exists" -> booleanValue(true);
                case "clipLauncherSlot" -> slot;
                default -> throw new AssertionError(method);
            });
            var target = proxy(PinnableCursorClip.class, (method, args) -> switch (method.getName()) {
                case "exists" -> booleanValue(true);
                case "clipLauncherSlot" -> slot;
                case "isPinned" -> proxy(SettableBooleanValue.class, this::pin);
                case "getPlayStop", "getLoopLength" -> beatTime(clipLength);
                case "getPlayStart", "getLoopStart" -> beatTime(0);
                case "setStepSize" -> { stepSize = (double) args[0]; yield null; }
                case "scrollToKey", "selectClip" -> null;
                case "scrollToStep" -> {
                    viewStart = (int) args[0];
                    notifyObserver();
                    yield null;
                }
                case "addNoteStepObserver" -> {
                    observer = (NoteStepChangedCallback) args[0];
                    notifyObserver();
                    yield null;
                }
                case "getStep" -> {
                    if (failRead) {
                        failRead = false;
                        throw new IllegalStateException("Injected readback failure");
                    }
                    yield noteStep(new Cell(viewStart + (int) args[1], (int) args[2], (int) args[0]));
                }
                case "moveStep" -> {
                    int from = viewStart + (int) args[1];
                    var source = new Cell(from, (int) args[2], (int) args[0]);
                    var destination = new Cell(from + (int) args[3], source.pitch(), source.channel());
                    write(() -> {
                        check(!notes.containsKey(destination), "Occupied destination: " + destination);
                        shortenOverlaps(source);
                        Double velocity = notes.remove(source);
                        check(velocity != null, "Missing source: " + source);
                        double duration = length(source);
                        lengths.remove(source);
                        notes.put(destination, velocity);
                        lengths.put(destination, duration);
                        shortenOverlaps(destination);
                    });
                    yield null;
                }
                default -> throw new AssertionError(method);
            });
            var host = proxy(ControllerHost.class, (method, args) -> switch (method.getName()) {
                case "createLauncherCursorClip" -> selected;
                case "createCursorTrack" -> proxy(CursorTrack.class, (trackMethod, trackArgs) -> {
                    check(trackMethod.getName().equals("createLauncherCursorClip"), trackMethod.toString());
                    check((int) trackArgs[2] == GRID_WIDTH, "Fixture and editor window sizes must agree");
                    return target;
                });
                case "scheduleTask" -> {
                    scheduledCount++;
                    scheduled.add((Runnable) args[0]);
                    yield null;
                }
                default -> throw new AssertionError(method);
            });
            editing = new LauncherEditing(host);
        }

        private Object pin(Method method, Object[] args) {
            return switch (method.getName()) {
                case "get" -> pinned;
                case "set" -> { pinned = (boolean) args[0]; yield null; }
                default -> throw new AssertionError(method);
            };
        }

        private NoteStep noteStep(Cell cell) {
            return proxy(NoteStep.class, (method, args) -> switch (method.getName()) {
                case "x" -> cell.tick() - viewStart;
                case "y" -> cell.pitch();
                case "channel" -> cell.channel();
                case "duration" -> length(cell);
                case "velocity" -> notes.getOrDefault(cell, 0.0) / 127;
                case "state" -> enumConstant(method.getReturnType(), notes.containsKey(cell) ? "NoteOn" : "Empty");
                case "setVelocity" -> {
                    double velocity = (double) args[0] * 127;
                    write(() -> notes.put(cell, velocity));
                    yield null;
                }
                case "setDuration" -> {
                    double length = (double) args[0];
                    write(() -> lengths.put(cell, length));
                    yield null;
                }
                default -> throw new AssertionError(method);
            });
        }

        private double length(Cell cell) {
            return lengths.getOrDefault(cell, 1.0 / 9600);
        }

        private void shortenOverlaps(Cell moved) {
            for (Cell other : notes.keySet()) {
                if (other.equals(moved) || other.pitch() != moved.pitch() || other.channel() != moved.channel()) {
                    continue;
                }
                Cell first = other.tick() < moved.tick() ? other : moved;
                double distance = Math.abs(other.tick() - moved.tick()) / 9600.0;
                if (length(first) > distance) {
                    lengths.put(first, distance);
                }
            }
        }

        private void notifyObserver() {
            if (observer == null) {
                return;
            }
            Set<Cell> updated = new HashSet<>();
            for (Cell cell : notes.keySet()) {
                int tick = cell.tick() - viewStart;
                if (tick >= 0 && tick < GRID_WIDTH) {
                    updated.add(new Cell(tick, cell.pitch(), cell.channel()));
                }
            }
            var changed = new HashSet<>(visible);
            changed.addAll(updated);
            for (Cell cell : changed) {
                observer.noteStepChanged(noteStep(new Cell(cell.tick() + viewStart, cell.pitch(), cell.channel())));
            }
            visible = updated;
        }

        private void write(Runnable action) {
            if (++writeCount == throwOnWrite) {
                throw new IllegalStateException("Injected write failure");
            }
            writes.add(action);
        }

        private void flush() {
            if (writes.isEmpty()) {
                return;
            }
            if (callbacksBeforeWrites > 0) {
                callbacksBeforeWrites--;
                return;
            }
            while (!writes.isEmpty()) {
                writes.remove().run();
            }
            notifyObserver();
            if (failNextReadback) {
                failNextReadback = false;
                failRead = true;
            }
        }

        private LauncherEditing.Snapshot begin() {
            return (LauncherEditing.Snapshot) request("begin", null, null);
        }

        private void preview(String token, List<LauncherEditing.Edit> notes) {
            request("preview", token, notes);
        }

        private Object request(String action, String token, List<LauncherEditing.Edit> edits) {
            var result = new CompletableFuture<Object>();
            editing.handle(new LauncherEditing.Request(action, token, edits), result);
            while (!result.isDone()) {
                check(!scheduled.isEmpty(), "Request completed without a reply");
                flush();
                scheduled.remove().run();
            }
            return result.join();
        }

        private void checkNotes(Map<Cell, Double> expected) {
            check(notes.keySet().equals(expected.keySet()), "Unexpected note positions: " + notes);
            expected.forEach((cell, velocity) -> check(Math.abs(notes.get(cell) - velocity) < 1e-5,
                    "Unexpected velocity at " + cell + ": " + notes.get(cell)));
        }
    }

    private static SettableBooleanValue booleanValue(boolean value) {
        return proxy(SettableBooleanValue.class, (method, args) -> method.getName().equals("get") ? value : null);
    }

    private static SettableBeatTimeValue beatTime(double value) {
        return proxy(SettableBeatTimeValue.class, (method, args) -> method.getName().equals("get") ? value : null);
    }

    private static Object enumConstant(Class<?> type, String name) {
        for (Object value : type.getEnumConstants()) {
            if (((Enum<?>) value).name().equals(name)) {
                return value;
            }
        }
        throw new AssertionError(name);
    }

    private static <T> T proxy(Class<T> type, BiFunction<Method, Object[], Object> handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (object, method, args) ->
                method.getName().equals("markInterested") ? null : handler.apply(method, args)));
    }
}
