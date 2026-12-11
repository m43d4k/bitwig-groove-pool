package groovepool;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import com.bitwig.extension.callback.BooleanValueChangedCallback;
import com.bitwig.extension.callback.StringValueChangedCallback;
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
    private static final int READBACK_ATTEMPTS = 3;
    private static final double VELOCITY_EPSILON = 0.00001;

    record Request(String action, String token, List<Edit> notes) {}
    record Edit(double start, double velocity) {}
    record Note(double start, double length, int pitch, int channel, double velocity) {}
    record Snapshot(String token, String name, double loopStart, double loopLength, double length, List<Note> notes) {}
    record Status(boolean selected, String name, String token, boolean targetSelected) {}
    private record Cell(int tick, int pitch, int channel) {}
    private record Change(int index, Note before, Note after) {
        Cell from() { return cell(before.start(), before); }
        Cell to() { return cell(after.start(), after); }
        boolean moves() { return !from().equals(to()); }
        int firstTick() { return Math.min(from().tick(), to().tick()); }
        int lastTick() { return Math.max(from().tick(), to().tick()); }
    }
    private enum Readback { APPLIED, UNCHANGED, UNCONFIRMED }

    private final ControllerHost host;
    private final Clip selected;
    private final PinnableCursorClip target;
    private final BooleanValue selectedSlot;
    private final StringValue selectedName;
    private final BooleanValue sameSlot;
    private final Set<Cell> notesInPage = new HashSet<>();
    private final List<Change> pending = new ArrayList<>();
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
                    checkTarget(false);
                    release();
                    reply.complete(status());
                }
                default -> throw new IllegalArgumentException("Unknown edit request.");
            }
        });
    }

    void observeStatus(Runnable changed) {
        var booleanChanged = (BooleanValueChangedCallback) value -> changed.run();
        selected.exists().addValueObserver(booleanChanged);
        selectedSlot.addValueObserver(booleanChanged);
        selectedName.addValueObserver((StringValueChangedCallback) value -> changed.run());
        sameSlot.addValueObserver(booleanChanged);
        target.exists().addValueObserver(booleanChanged);
        target.isPinned().addValueObserver(booleanChanged);
    }

    Status status() {
        boolean available = selected.exists().get() && selectedSlot.get();
        return new Status(available, available ? selectedName.get() : "", original == null ? null : original.token(),
                available && target.exists().get() && target.isPinned().get() && sameSlot.get());
    }

    private void begin(CompletableFuture<Object> reply) {
        if (original != null) {
            checkTarget(false);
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
            checkTarget(false);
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
        checkTarget(false);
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
        checkTarget(cancel);
        if (pending.isEmpty()) {
            applyConfirmed(desired, cancel, reply);
        } else {
            later(reply, () -> reconcile(true, READBACK_ATTEMPTS, reply, () -> applyConfirmed(desired, cancel, reply)));
        }
    }

    private void applyConfirmed(List<Edit> desired, boolean cancel, CompletableFuture<Object> reply) {
        checkTarget(cancel);
        if (desired == null || desired.size() != current.size()) {
            throw new IllegalArgumentException("The edit does not match the notes in this session.");
        }
        var planned = new ArrayList<Change>();
        var velocities = new ArrayList<Change>();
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
            Note moved = from;
            if (!source.equals(destination)) {
                if (Math.abs((long) source.tick() - destination.tick()) >= PAGE_SIZE) {
                    throw new IllegalArgumentException("The note movement is larger than Bitwig's edit window.");
                }
                moved = new Note(destination.tick() / (double) TICKS_PER_BEAT,
                        from.length(), from.pitch(), from.channel(), from.velocity());
                planned.add(new Change(i, from, moved));
            }
            if (!sameVelocity(from.velocity(), edit.velocity())) {
                velocities.add(new Change(i, moved,
                        new Note(moved.start(), moved.length(), moved.pitch(), moved.channel(), edit.velocity())));
            }
        }
        var ordered = new ArrayList<Change>();
        while (!planned.isEmpty()) {
            int previousCount = planned.size();
            for (var it = planned.iterator(); it.hasNext();) {
                Change move = it.next();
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
        velocities.sort(Comparator.comparingDouble(change -> change.before().start()));
        ordered.addAll(velocities);
        writeNext(ordered, 0, cancel, reply);
    }

    private void writeNext(List<Change> changes, int index, boolean cancel, CompletableFuture<Object> reply) {
        if (index == changes.size()) {
            if (cancel) {
                release();
            }
            reply.complete(status());
            return;
        }
        Change first = changes.get(index);
        int windowStart = fits(first, viewStart) ? viewStart : windowStart(first);
        int end = batchEnd(changes, index, windowStart);
        showWindow(windowStart, reply, () -> {
            checkTarget(cancel);
            List<Change> batch = changes.subList(index, end);
            for (Change change : batch) {
                if (change.moves() && isNote(step(change.to()))) {
                    throw new IllegalStateException("A destination step is occupied. No note at that step was overwritten.");
                }
                if (!matches(step(change.from()), change.before())) {
                    throw new IllegalStateException("A note changed in Bitwig. The requested edit was stopped.");
                }
            }
            for (Change change : batch) {
                checkTarget(cancel);
                issue(change);
            }
            later(reply, () -> reconcile(false, READBACK_ATTEMPTS, reply, () -> writeNext(changes, end, cancel, reply)));
        });
    }

    private static boolean fits(Change change, int windowStart) {
        return windowStart <= change.firstTick() && change.lastTick() - windowStart < PAGE_SIZE;
    }

    private static int windowStart(Change change) {
        int page = change.firstTick() / PAGE_SIZE * PAGE_SIZE;
        return fits(change, page) ? page : change.lastTick() - PAGE_SIZE + 1;
    }

    private static int batchEnd(List<Change> changes, int start, int windowStart) {
        var touched = new HashSet<Cell>();
        int end = start;
        // Only independent writes can share a readback. A move into another move's source needs a fresh view.
        while (end < changes.size()) {
            Change change = changes.get(end);
            if (!fits(change, windowStart) || touched.contains(change.from()) || touched.contains(change.to())) {
                break;
            }
            touched.add(change.from());
            touched.add(change.to());
            end++;
        }
        return end;
    }

    private void issue(Change change) {
        // Put the write on record before calling Bitwig so a failed call or readback can be reconciled later.
        if (change.moves()) {
            Cell from = change.from();
            pending.add(change);
            target.moveStep(from.channel(), from.tick() - viewStart, from.pitch(), change.to().tick() - from.tick(), 0);
        } else {
            NoteStep source = step(change.from());
            pending.add(change);
            source.setVelocity(change.after().velocity() / 127);
        }
    }

    private void reconcile(boolean recovering, int attempts, CompletableFuture<Object> reply, Runnable next) {
        checkPinned();
        for (var it = pending.iterator(); it.hasNext();) {
            Change change = it.next();
            Readback observed = readback(change);
            if (observed == Readback.APPLIED) {
                current.set(change.index(), change.after());
                it.remove();
            } else if (recovering && attempts == 1 && observed == Readback.UNCHANGED) {
                it.remove();
            }
        }
        if (pending.isEmpty()) {
            next.run();
        } else if (attempts > 1) {
            later(reply, () -> reconcile(recovering, attempts - 1, reply, next));
        } else {
            throw new IllegalStateException("Bitwig's last note changes could not be confirmed. The edit is still open.");
        }
    }

    private Readback readback(Change change) {
        NoteStep source = step(change.from());
        if (!change.moves()) {
            if (matches(source, change.after())) {
                return Readback.APPLIED;
            }
            return matches(source, change.before()) ? Readback.UNCHANGED : Readback.UNCONFIRMED;
        }
        NoteStep destination = step(change.to());
        if (!isNote(source) && matches(destination, change.after())) {
            return Readback.APPLIED;
        }
        return matches(source, change.before()) && !isNote(destination) ? Readback.UNCHANGED : Readback.UNCONFIRMED;
    }

    private void showWindow(int wanted, CompletableFuture<Object> reply, Runnable inspect) {
        checkPinned();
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

    private static boolean matches(NoteStep step, Note note) {
        return isNote(step) && Math.abs(step.duration() - note.length()) <= 1e-6
                && sameVelocity(step.velocity() * 127, note.velocity());
    }

    private void checkTarget(boolean restoring) {
        checkPinned();
        if (!restoring && (!sameSlot.get() || !selectedSlot.get())) {
            throw new IllegalStateException("The original Launcher clip is no longer selected.");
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
        pending.clear();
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
