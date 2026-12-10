package groovepool;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.bitwig.extension.controller.api.BooleanValue;
import com.bitwig.extension.controller.api.Clip;
import com.bitwig.extension.controller.api.ControllerHost;
import com.bitwig.extension.controller.api.NoteStep;
import com.bitwig.extension.controller.api.PinnableCursorClip;
import com.bitwig.extension.controller.api.StringValue;

final class LauncherEditing {
    private static final int TICKS_PER_BEAT = 960;
    private static final int PAGE_SIZE = 4096;
    private static final int SETTLE = 70;
    private static final double VELOCITY_EPSILON = 0.00001;

    record Request(String action, String token, List<Edit> notes) {}
    record Edit(double start, double velocity) {}
    record Note(double start, double length, int pitch, int channel, double velocity) {}
    record Snapshot(String token, String name, double loopStart, double loopLength, double length, List<Note> notes) {}
    record Status(boolean selected, String name, String token, boolean targetSelected) {}
    private record Cell(int tick, int pitch, int channel) {}
    private record Move(int index, Cell from, Cell to) {}

    private final ControllerHost host;
    private final Clip selected;
    private final PinnableCursorClip target;
    private final BooleanValue selectedSlot;
    private final StringValue selectedName;
    private final BooleanValue sameSlot;
    private final Set<Cell> notesInPage = new HashSet<>();
    private Snapshot original;
    private ArrayList<Note> current;
    private int viewStart;

    LauncherEditing(ControllerHost host) {
        this.host = host;
        selected = host.createLauncherCursorClip(1, 1);
        var slot = selected.clipLauncherSlot();
        selectedSlot = slot.isSelected();
        selectedName = slot.name();
        var track = host.createCursorTrack("groove-pool-track", "Groove Pool Track", 0, 8, true);
        target = track.createLauncherCursorClip("groove-pool-clip", "Groove Pool Clip", PAGE_SIZE, 128);
        sameSlot = target.clipLauncherSlot().createEqualsValue(slot);

        selected.exists().markInterested();
        selectedSlot.markInterested();
        selectedName.markInterested();
        sameSlot.markInterested();
        target.exists().markInterested();
        target.isPinned().markInterested();
        target.getPlayStop().markInterested();
        target.getPlayStart().markInterested();
        target.getLoopStart().markInterested();
        target.getLoopLength().markInterested();
        target.setStepSize(1.0 / TICKS_PER_BEAT);
        target.scrollToKey(0);
        target.addNoteStepObserver(this::onStep);
    }

    void handle(Request request, CompletableFuture<Object> reply) {
        run(reply, () -> {
            switch (request.action()) {
                case "status" -> reply.complete(status());
                case "begin" -> begin(reply);
                case "preview" -> {
                    checkSession(request.token());
                    apply(request.notes(), false, reply);
                }
                case "cancel" -> {
                    checkSession(request.token());
                    List<Edit> saved = original.notes().stream().map(n -> new Edit(n.start(), n.velocity())).toList();
                    apply(saved, true, reply);
                }
                case "commit" -> {
                    checkSession(request.token());
                    release();
                    reply.complete(status());
                }
                default -> throw new IllegalArgumentException("Unknown edit request.");
            }
        });
    }

    private Status status() {
        boolean available = selected.exists().get() && selectedSlot.get();
        return new Status(available, available ? selectedName.get() : "", original == null ? null : original.token(),
                available && target.exists().get() && target.isPinned().get() && sameSlot.get());
    }

    private void begin(CompletableFuture<Object> reply) {
        if (original != null) {
            checkTarget();
            reply.complete(original);
            return;
        }
        if (!status().selected()) {
            throw new IllegalStateException("Select a Launcher MIDI clip in Bitwig.");
        }
        reply.whenComplete((snapshot, error) -> {
            if (error != null) {
                release();
            }
        });
        String name = selectedName.get();
        target.selectClip(selected);
        target.isPinned().set(true);
        target.scrollToStep(0);
        viewStart = 0;
        later(reply, () -> {
            checkTarget();
            double loopStart = target.getLoopStart().get();
            double loopLength = target.getLoopLength().get();
            double playStop = target.getPlayStop().get();
            double end = Math.max(playStop, loopStart + loopLength);
            if (!Double.isFinite(end) || end <= 0 || end * TICKS_PER_BEAT >= Integer.MAX_VALUE
                    || loopStart < 0 || target.getPlayStart().get() < 0) {
                throw new IllegalStateException("The selected clip has an unsupported time range.");
            }
            int lastStep = Math.max(0, (int) Math.ceil(end * TICKS_PER_BEAT) - 1);
            readPages(lastStep, new ArrayList<>(), name, loopStart, loopLength, playStop, reply);
        });
    }

    private void readPages(int lastStep, ArrayList<Note> all, String name, double loopStart, double loopLength,
                           double playStop, CompletableFuture<Object> reply) {
        checkTarget();
        double offset = viewStart / (double) TICKS_PER_BEAT;
        for (Cell cell : notesInPage) {
            var step = target.getStep(cell.channel(), cell.tick(), cell.pitch());
            if (isNote(step)) {
                all.add(new Note(offset + cell.tick() / (double) TICKS_PER_BEAT,
                        step.duration(), cell.pitch(), cell.channel(), step.velocity() * 127));
            }
        }
        if (lastStep - viewStart >= PAGE_SIZE) {
            showWindow(viewStart + PAGE_SIZE, reply,
                    () -> readPages(lastStep, all, name, loopStart, loopLength, playStop, reply));
            return;
        }
        if (all.isEmpty()) {
            throw new IllegalStateException("The selected Launcher clip has no editable MIDI notes.");
        }
        all.sort(Comparator.comparingDouble(Note::start).thenComparingInt(Note::pitch).thenComparingInt(Note::channel));
        original = new Snapshot(UUID.randomUUID().toString(), name, loopStart, loopLength, playStop, List.copyOf(all));
        current = all;
        reply.complete(original);
    }

    private void onStep(NoteStep step) {
        Cell cell = new Cell(step.x(), step.y(), step.channel());
        if (isNote(step)) {
            notesInPage.add(cell);
        } else {
            notesInPage.remove(cell);
        }
    }

    private void apply(List<Edit> desired, boolean cancel, CompletableFuture<Object> reply) {
        checkTarget();
        if (desired == null || desired.size() != current.size()) {
            throw new IllegalArgumentException("The edit does not match the notes in this session.");
        }
        var planned = new ArrayList<Move>();
        var positions = new HashSet<Cell>();
        var occupied = new HashSet<Cell>();
        for (int i = 0; i < current.size(); i++) {
            Note from = current.get(i);
            Edit edit = desired.get(i);
            if (edit == null || !Double.isFinite(edit.start()) || edit.start() < 0
                    || edit.start() * TICKS_PER_BEAT >= Integer.MAX_VALUE
                    || !Double.isFinite(edit.velocity()) || edit.velocity() < 0 || edit.velocity() > 127) {
                throw new IllegalArgumentException("A note falls outside the writable position or velocity range.");
            }
            Cell source = cell(from.start(), from);
            Cell destination = cell(edit.start(), from);
            if (!positions.add(destination) || !occupied.add(source)) {
                throw new IllegalArgumentException("Two notes share the same position, pitch and channel on the Bitwig grid.");
            }
            if (!source.equals(destination)) {
                if (Math.abs((long) source.tick() - destination.tick()) >= PAGE_SIZE) {
                    throw new IllegalArgumentException("The note movement is larger than Bitwig's edit window.");
                }
                planned.add(new Move(i, source, destination));
            }
        }
        var ordered = new ArrayList<Move>();
        while (!planned.isEmpty()) {
            int previousCount = planned.size();
            for (var it = planned.iterator(); it.hasNext();) {
                Move move = it.next();
                if (occupied.add(move.to())) {
                    occupied.remove(move.from());
                    ordered.add(move);
                    it.remove();
                }
            }
            if (planned.size() == previousCount) {
                throw new IllegalArgumentException("The notes cannot exchange positions in-place on the Bitwig grid.");
            }
        }
        moveNext(ordered, 0, desired, cancel, reply);
    }

    private void moveNext(List<Move> moves, int index, List<Edit> desired, boolean cancel, CompletableFuture<Object> reply) {
        if (index == moves.size()) {
            setVelocities(0, desired, cancel, reply);
            return;
        }
        Move move = moves.get(index);
        int first = Math.min(move.from().tick(), move.to().tick());
        int last = Math.max(move.from().tick(), move.to().tick());
        int windowStart = Math.max(0, last - PAGE_SIZE + 1);
        if (viewStart <= first && last - viewStart < PAGE_SIZE) {
            windowStart = viewStart;
        }
        showWindow(windowStart, reply, () -> {
            checkTarget();
            if (isNote(step(move.to()))) {
                throw new IllegalStateException("A destination step is occupied. No note at that step was overwritten.");
            }
            Note note = current.get(move.index());
            checkNote(step(move.from()), note);
            target.moveStep(note.channel(), move.from().tick() - viewStart, note.pitch(),
                    move.to().tick() - move.from().tick(), 0);
            later(reply, () -> {
                checkPinned();
                checkNote(step(move.to()), note);
                current.set(move.index(), new Note(move.to().tick() / (double) TICKS_PER_BEAT,
                        note.length(), note.pitch(), note.channel(), note.velocity()));
                moveNext(moves, index + 1, desired, cancel, reply);
            });
        });
    }

    private void setVelocities(int index, List<Edit> desired, boolean cancel, CompletableFuture<Object> reply) {
        while (index < current.size() && sameVelocity(current.get(index).velocity(), desired.get(index).velocity())) {
            index++;
        }
        if (index == current.size()) {
            if (cancel) {
                release();
            }
            reply.complete(status());
            return;
        }
        int noteIndex = index;
        Note note = current.get(index);
        double requested = desired.get(index).velocity();
        Cell location = cell(note.start(), note);
        int windowStart = location.tick() >= viewStart && location.tick() - viewStart < PAGE_SIZE
                ? viewStart : location.tick() / PAGE_SIZE * PAGE_SIZE;
        showWindow(windowStart, reply, () -> {
            checkTarget();
            var step = step(location);
            checkNote(step, note);
            step.setVelocity(requested / 127);
            later(reply, () -> {
                checkPinned();
                var changed = new Note(note.start(), note.length(), note.pitch(), note.channel(), requested);
                checkNote(step(location), changed);
                current.set(noteIndex, changed);
                setVelocities(noteIndex + 1, desired, cancel, reply);
            });
        });
    }

    private void showWindow(int wanted, CompletableFuture<Object> reply, Runnable inspect) {
        checkTarget();
        if (viewStart == wanted) {
            inspect.run();
            return;
        }
        target.scrollToStep(wanted);
        viewStart = wanted;
        later(reply, inspect);
    }

    private NoteStep step(Cell cell) {
        return target.getStep(cell.channel(), cell.tick() - viewStart, cell.pitch());
    }

    private static Cell cell(double start, Note note) {
        return new Cell((int) Math.round(start * TICKS_PER_BEAT), note.pitch(), note.channel());
    }

    private static boolean isNote(NoteStep step) {
        return step.state().name().equals("NoteOn");
    }

    private static boolean sameVelocity(double first, double second) {
        return Math.abs(first - second) <= VELOCITY_EPSILON;
    }

    private static void checkNote(NoteStep step, Note note) {
        if (!isNote(step) || Math.abs(step.duration() - note.length()) > 1e-6
                || !sameVelocity(step.velocity() * 127, note.velocity())) {
            throw new IllegalStateException("A note changed in Bitwig. The requested edit was stopped.");
        }
    }

    private void checkTarget() {
        checkPinned();
        if (!sameSlot.get() || !selectedSlot.get()) {
            throw new IllegalStateException("Select the original Launcher clip before changing or restoring it.");
        }
    }

    private void checkPinned() {
        if (!target.exists().get() || !target.isPinned().get()) {
            throw new IllegalStateException("Bitwig no longer has the original Launcher clip pinned.");
        }
    }

    private void checkSession(String token) {
        if (original == null || !original.token().equals(token)) {
            throw new IllegalArgumentException("This edit session has ended.");
        }
    }

    private void release() {
        target.isPinned().set(false);
        original = null;
        current = null;
    }

    private void later(CompletableFuture<Object> reply, Runnable action) {
        host.scheduleTask(() -> run(reply, action), SETTLE);
    }

    private static void run(CompletableFuture<Object> reply, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException error) {
            reply.completeExceptionally(error);
        }
    }
}
