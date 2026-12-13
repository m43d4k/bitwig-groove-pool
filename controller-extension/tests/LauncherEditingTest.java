package groovepool;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

import com.bitwig.extension.callback.NoteStepChangedCallback;
import com.bitwig.extension.controller.api.Clip;
import com.bitwig.extension.controller.api.ClipLauncherSlot;
import com.bitwig.extension.controller.api.ClipLauncherSlotBank;
import com.bitwig.extension.controller.api.ClipLauncherSlotOrScene;
import com.bitwig.extension.controller.api.ControllerHost;
import com.bitwig.extension.controller.api.CursorTrack;
import com.bitwig.extension.controller.api.InsertionPoint;
import com.bitwig.extension.controller.api.IntegerValue;
import com.bitwig.extension.controller.api.NoteStep;
import com.bitwig.extension.controller.api.PinnableCursorClip;
import com.bitwig.extension.controller.api.SettableBeatTimeValue;
import com.bitwig.extension.controller.api.SettableBooleanValue;
import com.bitwig.extension.controller.api.SettableIntegerValue;
import com.bitwig.extension.controller.api.StringValue;
import com.bitwig.extension.controller.api.Track;

final class LauncherEditingTest {
    public static void main(String[] args) {
        List<String> tests = args.length == 0
                ? List.of("copy", "source-track", "full", "switch", "failed", "fine-timing", "overlap", "move-readback",
                        "delayed", "batching", "dependency", "windows")
                : List.of(args);
        for (String name : tests) {
            switch (name) {
                case "copy" -> namesIndependentCopies();
                case "source-track" -> followsTheSelectedClipsTrack();
                case "full" -> rejectsFullTrack();
                case "switch" -> rejectsChangedSelection();
                case "failed" -> leavesSourceIntactAfterWriteFailure();
                case "fine-timing" -> applies808Timing();
                case "overlap" -> keepsTimingWhenMovedNotesOverlap();
                case "move-readback" -> handlesLengthsChangedDuringMoves();
                case "delayed" -> waitsForDelayedWrites();
                case "batching" -> batchesIndependentChanges();
                case "dependency" -> separatesDependentMoves();
                case "windows" -> separatesWindows();
                default -> throw new IllegalArgumentException(name);
            }
            System.out.println("Passed: " + name);
        }
    }

    private static void namesIndependentCopies() {
        var cell = new Cell(20, 60, 0);
        var originals = Map.of(cell, 96.0);
        var fixture = new Fixture(originals);
        fixture.selectOnCopy = true;
        fixture.delayedSourceSelection = true;
        check(fixture.apply(fixture.prepare(), List.of(edit(20, 70))).equals("Fixture · Swing"), "First copy name");
        check(fixture.selectedScene == 0, "Apply must wait for the source selection to be restored");
        check(fixture.apply(fixture.prepare(), List.of(edit(20, 80))).equals("Fixture · Swing (2)"), "Repeated copy name");
        check(fixture.clips.size() == 3 && fixture.selectedScene == 0, "Keep three clips and select the source");
        check(fixture.clips.get(0).notes.equals(originals), "The source must remain unchanged");
        check(fixture.clips.get(1).notes.equals(Map.of(cell, 70.0)), "The first copy must remain unchanged");
        check(fixture.clips.get(2).notes.equals(Map.of(cell, 80.0)), "Only the second copy receives the second edit");
        check(fixture.moveCount == 0, "Changing only velocity must not move notes");

        fixture.clips.get(0).name = "";
        check(fixture.apply(fixture.prepare(), List.of(edit(20, 80))).equals("Swing"), "Use only the groove for an unnamed source");
    }

    private static void rejectsFullTrack() {
        var fixture = new Fixture(Map.of(new Cell(20, 60, 0), 96.0));
        fixture.sceneCount = 1;
        expectFailure(() -> fixture.apply(fixture.prepare(), List.of(edit(20, 70))),
                "This track has no empty Launcher slot.");
        check(fixture.clips.size() == 1 && fixture.writeCount == 0, "A full track must remain unchanged");
    }

    private static void followsTheSelectedClipsTrack() {
        var cell = new Cell(20, 60, 0);
        var fixture = new Fixture(Map.of(cell, 96.0));
        fixture.cursorOnSourceTrack = false;

        fixture.apply(fixture.prepare(), List.of(edit(20, 70)));

        fixture.checkNotes(0, Map.of(cell, 96.0));
        fixture.checkNotes(1, Map.of(cell, 70.0));
    }

    private static void rejectsChangedSelection() {
        var fixture = new Fixture(Map.of(new Cell(20, 60, 0), 96.0));
        fixture.clips.put(1, new ClipData("Other", Map.of(new Cell(30, 60, 0), 90.0)));
        var snapshot = fixture.prepare();
        fixture.select(1);
        expectFailure(() -> fixture.apply(snapshot, List.of(edit(20, 70))),
                "The original Launcher clip is no longer selected.");
        check(fixture.clips.size() == 2 && fixture.writeCount == 0, "Changing selection must not create a clip or write notes");
        fixture.apply(fixture.prepare(), List.of(edit(30, 75)));
    }

    private static void leavesSourceIntactAfterWriteFailure() {
        var originals = Map.of(new Cell(20, 60, 0), 96.0, new Cell(30, 61, 0), 94.0);
        var fixture = new Fixture(originals);
        fixture.throwOnWrite = 2;
        expectFailure(() -> fixture.apply(fixture.prepare(), List.of(edit(28, 96), edit(38, 94))),
                "Injected write failure\nA new clip may remain in the Launcher.");
        fixture.flush();
        check(fixture.clips.size() == 2 && fixture.clips.get(0).notes.equals(originals), "A failed Apply changes only its copy");
        check(!fixture.targetPinned && !fixture.trackPinned, "Failure must release both pins");
        fixture.apply(fixture.prepare(), List.of(edit(28, 96), edit(38, 94)));
        check(fixture.clips.size() == 3, "The next Apply must start independently");
    }

    private static void applies808Timing() {
        var cell = new Cell(9600, 60, 0);
        var fixture = new Fixture(Map.of(cell, 96.0));
        double grooveStart = 0.9995637175324675;
        fixture.apply(fixture.prepare(), List.of(new LauncherEditing.Edit(grooveStart, 96)));
        var applied = fixture.clips.get(1).notes.keySet().iterator().next();
        check(applied.tick() < cell.tick() && Math.abs(applied.tick() * fixture.stepSize - grooveStart) < 0.00006,
                "The copy must retain the groove's fine timing");
        check(fixture.clips.get(0).notes.containsKey(cell), "The original position must remain");
    }

    private static void keepsTimingWhenMovedNotesOverlap() {
        var originals = Map.of(new Cell(0, 17, 0), 100.0, new Cell(9600, 17, 0), 100.0,
                new Cell(19200, 17, 0), 100.0, new Cell(28800, 17, 0), 100.0);
        var expected = Map.of(new Cell(0, 17, 0), 100.0, new Cell(9596, 17, 0), 100.0,
                new Cell(19193, 17, 0), 100.0, new Cell(28789, 17, 0), 100.0);
        var fixture = new Fixture(originals);
        originals.keySet().forEach(cell -> fixture.clips.get(0).lengths.put(cell, 1.0));
        fixture.apply(fixture.prepare(), List.of(edit(0, 100), edit(9596, 100), edit(19193, 100), edit(28789, 100)));
        fixture.checkNotes(1, expected);
        fixture.checkLengths(1, Map.of(new Cell(0, 17, 0), 9596 / 9600.0, new Cell(9596, 17, 0), 9597 / 9600.0,
                new Cell(19193, 17, 0), 9596 / 9600.0, new Cell(28789, 17, 0), 1.0));
        fixture.checkNotes(0, originals);
    }

    private static void waitsForDelayedWrites() {
        var cell = new Cell(20, 60, 0);
        var fixture = new Fixture(Map.of(cell, 96.0));
        fixture.callbacksBeforeWrites = 2;
        fixture.apply(fixture.prepare(), List.of(edit(20, 70)));
        fixture.checkNotes(1, Map.of(cell, 70.0));
        fixture.checkNotes(0, Map.of(cell, 96.0));
    }

    private static void handlesLengthsChangedDuringMoves() {
        var originals = Map.of(new Cell(0, 41, 0), 100.0, new Cell(9600, 41, 0), 100.0,
                new Cell(19200, 41, 0), 100.0, new Cell(28800, 41, 0), 100.0);
        var expected = Map.of(new Cell(0, 41, 0), 100.0, new Cell(9584, 41, 0), 100.0,
                new Cell(19201, 41, 0), 100.0, new Cell(28797, 41, 0), 100.0);
        var fixture = new Fixture(originals);
        originals.keySet().forEach(cell -> fixture.clips.get(0).lengths.put(cell, 1.0));
        fixture.moveReadbackLengths = Map.of(new Cell(19201, 41, 0), 0.9996871948242188,
                new Cell(28797, 41, 0), 0.9998960494995117);
        fixture.apply(fixture.prepare(), List.of(edit(0, 100), edit(9584, 100), edit(19201, 100), edit(28797, 100)));
        fixture.checkNotes(1, expected);
        fixture.checkLengths(1, Map.of(new Cell(0, 41, 0), 9584 / 9600.0, new Cell(9584, 41, 0), 1.0,
                new Cell(19201, 41, 0), 0.9996871948242188, new Cell(28797, 41, 0), 0.9998960494995117));
        fixture.checkNotes(0, originals);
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
        var snapshot = fixture.prepare();
        fixture.apply(snapshot, edits);
        fixture.checkNotes(1, expected);
        check(fixture.writeFlushes == 2, "Group independent moves and velocity writes into two batches");
        fixture.checkNotes(0, original);
    }

    private static void separatesDependentMoves() {
        var originals = Map.of(new Cell(20, 60, 0), 96.0, new Cell(30, 60, 0), 75.0);
        var fixture = new Fixture(originals);
        fixture.apply(fixture.prepare(), List.of(edit(30, 96), edit(40, 75)));
        fixture.checkNotes(1, Map.of(new Cell(30, 60, 0), 96.0, new Cell(40, 60, 0), 75.0));
        fixture.checkNotes(0, originals);
    }

    private static void separatesWindows() {
        int edge = Fixture.GRID_WIDTH;
        var originals = Map.of(new Cell(20, 60, 0), 96.0,
                new Cell(edge - 8, 60, 0), 90.0, new Cell(edge + 24, 61, 0), 75.0);
        var fixture = new Fixture(originals);
        for (int scene = 1; scene <= 8; scene++) {
            fixture.clips.put(scene, new ClipData("Unrelated", Map.of()));
        }
        fixture.clips.get(8).name = "Fixture · Swing";
        var snapshot = fixture.prepare();
        check(snapshot.notes().size() == originals.size(), "Read all pages of the selected clip");
        String name = fixture.apply(snapshot, List.of(edit(30, 105), edit(edge + 2, 91), edit(edge + 34, 72)));
        check(name.equals("Fixture · Swing (2)"), "Check for name collisions across scene banks");
        fixture.checkNotes(9, Map.of(new Cell(30, 60, 0), 105.0,
                new Cell(edge + 2, 60, 0), 91.0, new Cell(edge + 34, 61, 0), 72.0));
        fixture.checkNotes(0, originals);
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

    private static final class ClipData {
        String name;
        final Map<Cell, Double> notes;
        final Map<Cell, Double> lengths = new HashMap<>();

        ClipData(String name, Map<Cell, Double> notes) {
            this.name = name;
            this.notes = new HashMap<>(notes);
        }

        double length(Cell cell) {
            return lengths.getOrDefault(cell, 1.0 / 9600);
        }
    }

    private static final class Fixture {
        private static final int GRID_WIDTH = 40_960;
        private final Map<Integer, ClipData> clips = new HashMap<>();
        private final Map<ClipLauncherSlot, IntSupplier> sceneBySlot = new IdentityHashMap<>();
        private final ArrayDeque<Runnable> scheduled = new ArrayDeque<>();
        private final ArrayDeque<Runnable> writes = new ArrayDeque<>();
        private final LauncherEditing editing;
        private NoteStepChangedCallback observer;
        private Set<Cell> visible = Set.of();
        private boolean targetPinned;
        private boolean trackPinned;
        private boolean cursorOnSourceTrack = true;
        private boolean selectOnCopy;
        private boolean delayedSourceSelection;
        private int selectedScene;
        private int targetScene;
        private int slotOffset;
        private int sceneCount = 12;
        private int writeCount;
        private int writeFlushes;
        private int moveCount;
        private Map<Cell, Double> moveReadbackLengths = Map.of();
        private int throwOnWrite;
        private int callbacksBeforeWrites;
        private int viewStart;
        private double stepSize;

        Fixture(Map<Cell, Double> originals) {
            clips.put(0, new ClipData("Fixture", originals));
            double clipLength = originals.keySet().stream().anyMatch(cell -> cell.tick() >= GRID_WIDTH) ? 8 : 4;
            var selectedSlot = launcherSlot(() -> selectedScene);
            var targetSlot = launcherSlot(() -> targetScene);
            var selectedTrack = proxy(Track.class, (method, args) -> { throw new AssertionError(method); });
            var bank = proxy(ClipLauncherSlotBank.class, (method, args) -> switch (method.getName()) {
                case "getItemAt" -> launcherSlot(() -> slotOffset + (int) args[0]);
                case "itemCount" -> integer(() -> sceneCount);
                case "scrollPosition" -> proxy(SettableIntegerValue.class, (valueMethod, values) -> switch (valueMethod.getName()) {
                    case "get" -> slotOffset;
                    case "set" -> {
                        slotOffset = Math.min((int) values[0], Math.max(0, sceneCount - 8));
                        yield null;
                    }
                    default -> throw new AssertionError(valueMethod);
                });
                default -> throw new AssertionError(method);
            });
            var selected = proxy(Clip.class, (method, args) -> switch (method.getName()) {
                case "exists" -> booleanValue(clips.containsKey(selectedScene));
                case "clipLauncherSlot" -> selectedSlot;
                case "getTrack" -> selectedTrack;
                default -> throw new AssertionError(method);
            });
            var target = proxy(PinnableCursorClip.class, (method, args) -> switch (method.getName()) {
                case "exists" -> booleanValue(cursorOnSourceTrack && clips.containsKey(targetScene));
                case "clipLauncherSlot" -> targetSlot;
                case "isPinned" -> proxy(SettableBooleanValue.class, this::pinTarget);
                case "getPlayStop", "getLoopLength" -> beatTime(clipLength);
                case "getPlayStart", "getLoopStart" -> beatTime(0);
                case "setStepSize" -> { stepSize = (double) args[0]; yield null; }
                case "scrollToKey" -> null;
                case "selectClip" -> {
                    targetScene = selectedScene;
                    notifyObserver();
                    yield null;
                }
                case "setName" -> {
                    check(targetScene != 0 && targetPinned, "Only a pinned copy may be renamed");
                    clips.get(targetScene).name = (String) args[0];
                    yield null;
                }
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
                case "getStep" -> noteStep(new Cell(viewStart + (int) args[1], (int) args[2], (int) args[0]));
                case "moveStep" -> {
                    int from = viewStart + (int) args[1];
                    var source = new Cell(from, (int) args[2], (int) args[0]);
                    var destination = new Cell(from + (int) args[3], source.pitch(), source.channel());
                    moveCount++;
                    write(clip -> {
                        check(!clip.notes.containsKey(destination), "Occupied destination: " + destination);
                        shortenOverlaps(clip, source);
                        Double velocity = clip.notes.remove(source);
                        check(velocity != null, "Missing source: " + source);
                        double duration = clip.length(source);
                        clip.lengths.remove(source);
                        clip.notes.put(destination, velocity);
                        clip.lengths.put(destination, duration);
                        shortenOverlaps(clip, destination);
                        if (moveReadbackLengths.containsKey(destination)) {
                            clip.lengths.put(destination, moveReadbackLengths.get(destination));
                        }
                    });
                    yield null;
                }
                default -> throw new AssertionError(method);
            });
            var host = proxy(ControllerHost.class, (method, args) -> switch (method.getName()) {
                case "createLauncherCursorClip" -> selected;
                case "createCursorTrack" -> proxy(CursorTrack.class, (trackMethod, trackArgs) -> switch (trackMethod.getName()) {
                    case "createLauncherCursorClip" -> {
                        check((int) trackArgs[2] == GRID_WIDTH, "Fixture and editor window sizes must agree");
                        yield target;
                    }
                    case "clipLauncherSlotBank" -> bank;
                    case "selectChannel" -> {
                        check(trackArgs[0] == selectedTrack, "Use the selected Launcher's track");
                        cursorOnSourceTrack = true;
                        yield null;
                    }
                    case "isPinned" -> proxy(SettableBooleanValue.class, this::pinTrack);
                    case "selectSlot" -> {
                        int scene = (int) trackArgs[0];
                        if (delayedSourceSelection) {
                            scheduled.add(() -> scheduled.add(() -> select(scene)));
                        } else {
                            select(scene);
                        }
                        yield null;
                    }
                    default -> throw new AssertionError(trackMethod);
                });
                case "scheduleTask" -> {
                    if ((long) args[1] < 1000) {
                        scheduled.add((Runnable) args[0]);
                    }
                    yield null;
                }
                default -> throw new AssertionError(method);
            });
            editing = new LauncherEditing(host);
        }

        private ClipLauncherSlot launcherSlot(IntSupplier scene) {
            var slot = proxy(ClipLauncherSlot.class, (method, args) -> switch (method.getName()) {
                case "isSelected" -> proxy(SettableBooleanValue.class, (valueMethod, ignored) ->
                        valueMethod.getName().equals("get") ? scene.getAsInt() == selectedScene : null);
                case "sceneIndex" -> integer(scene);
                case "hasContent" -> proxy(SettableBooleanValue.class, (valueMethod, ignored) ->
                        valueMethod.getName().equals("get") ? clips.containsKey(scene.getAsInt()) : null);
                case "createEqualsValue" -> proxy(SettableBooleanValue.class, (valueMethod, ignored) ->
                        valueMethod.getName().equals("get") ? scene.getAsInt() == sceneBySlot.get(args[0]).getAsInt() : null);
                case "name" -> proxy(StringValue.class, (nameMethod, ignored) -> {
                    ClipData clip = clips.get(scene.getAsInt());
                    return nameMethod.getName().equals("get") ? clip == null ? "" : clip.name : null;
                });
                case "select" -> { select(scene.getAsInt()); yield null; }
                case "replaceInsertionPoint" -> proxy(InsertionPoint.class, (insertMethod, insertArgs) -> {
                    check(insertMethod.getName().equals("copySlotsOrScenes"), insertMethod.toString());
                    int destination = scene.getAsInt();
                    int source = sceneBySlot.get(((ClipLauncherSlotOrScene[]) insertArgs[0])[0]).getAsInt();
                    check(trackPinned && !clips.containsKey(destination), "Copies require a pinned track and an empty slot");
                    ClipData original = clips.get(source);
                    var copy = new ClipData(original.name, original.notes);
                    copy.lengths.putAll(original.lengths);
                    clips.put(destination, copy);
                    if (selectOnCopy) {
                        select(destination);
                    }
                    return null;
                });
                default -> throw new AssertionError(method);
            });
            sceneBySlot.put(slot, scene);
            return slot;
        }

        private void select(int scene) {
            selectedScene = scene;
            if (!targetPinned) {
                targetScene = scene;
                notifyObserver();
            }
        }

        private Object pinTarget(Method method, Object[] args) {
            return switch (method.getName()) {
                case "get" -> targetPinned;
                case "set" -> { targetPinned = (boolean) args[0]; yield null; }
                default -> throw new AssertionError(method);
            };
        }

        private Object pinTrack(Method method, Object[] args) {
            return switch (method.getName()) {
                case "get" -> trackPinned;
                case "set" -> { trackPinned = (boolean) args[0]; yield null; }
                default -> throw new AssertionError(method);
            };
        }

        private NoteStep noteStep(Cell cell) {
            ClipData clip = clips.get(targetScene);
            return proxy(NoteStep.class, (method, args) -> switch (method.getName()) {
                case "x" -> cell.tick() - viewStart;
                case "y" -> cell.pitch();
                case "channel" -> cell.channel();
                case "duration" -> clip.length(cell);
                case "velocity" -> clip.notes.getOrDefault(cell, 0.0) / 127;
                case "state" -> enumConstant(method.getReturnType(), clip.notes.containsKey(cell) ? "NoteOn" : "Empty");
                case "setVelocity" -> {
                    double velocity = (double) args[0] * 127;
                    write(target -> target.notes.put(cell, velocity));
                    yield null;
                }
                case "setDuration" -> {
                    double length = (double) args[0];
                    write(target -> target.lengths.put(cell, length));
                    yield null;
                }
                default -> throw new AssertionError(method);
            });
        }

        private static void shortenOverlaps(ClipData clip, Cell moved) {
            for (Cell other : clip.notes.keySet()) {
                if (other.equals(moved) || other.pitch() != moved.pitch() || other.channel() != moved.channel()) {
                    continue;
                }
                Cell first = other.tick() < moved.tick() ? other : moved;
                double distance = Math.abs(other.tick() - moved.tick()) / 9600.0;
                if (clip.length(first) > distance) {
                    clip.lengths.put(first, distance);
                }
            }
        }

        private void notifyObserver() {
            if (observer == null) {
                return;
            }
            Set<Cell> updated = new HashSet<>();
            for (Cell cell : clips.get(targetScene).notes.keySet()) {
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

        private void write(Consumer<ClipData> action) {
            check(targetScene != 0 && targetPinned, "Only a pinned copy may receive note writes");
            if (++writeCount == throwOnWrite) {
                throw new IllegalStateException("Injected write failure");
            }
            ClipData clip = clips.get(targetScene);
            writes.add(() -> action.accept(clip));
        }

        private void flush() {
            if (writes.isEmpty()) {
                return;
            }
            if (callbacksBeforeWrites > 0) {
                callbacksBeforeWrites--;
                return;
            }
            writeFlushes++;
            while (!writes.isEmpty()) {
                writes.remove().run();
            }
            notifyObserver();
        }

        private LauncherEditing.Snapshot prepare() {
            return (LauncherEditing.Snapshot) request(new LauncherEditing.Request("prepare", null, null, null));
        }

        private String apply(LauncherEditing.Snapshot snapshot, List<LauncherEditing.Edit> notes) {
            return (String) request(new LauncherEditing.Request("apply", snapshot.token(), "Swing", notes));
        }

        private Object request(LauncherEditing.Request request) {
            var result = new CompletableFuture<Object>();
            editing.handle(request, result);
            while (!result.isDone()) {
                check(!scheduled.isEmpty(), "Request completed without a reply");
                flush();
                scheduled.remove().run();
            }
            return result.join();
        }

        private void checkNotes(int scene, Map<Cell, Double> expected) {
            Map<Cell, Double> notes = clips.get(scene).notes;
            check(notes.keySet().equals(expected.keySet()), "Unexpected note positions: " + notes);
            expected.forEach((cell, velocity) -> check(Math.abs(notes.get(cell) - velocity) < 1e-5,
                    "Unexpected velocity at " + cell + ": " + notes.get(cell)));
        }

        private void checkLengths(int scene, Map<Cell, Double> expected) {
            expected.forEach((cell, length) -> check(Math.abs(clips.get(scene).length(cell) - length) <= 1e-6,
                    "Unexpected length at " + cell + ": " + clips.get(scene).length(cell)));
        }
    }

    private static SettableBooleanValue booleanValue(boolean value) {
        return proxy(SettableBooleanValue.class, (method, args) -> method.getName().equals("get") ? value : null);
    }

    private static IntegerValue integer(IntSupplier value) {
        return proxy(IntegerValue.class, (method, args) -> method.getName().equals("get") ? value.getAsInt() : null);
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
