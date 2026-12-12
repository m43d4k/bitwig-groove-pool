package groovepool;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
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
    private static final int TICKS_PER_BEAT = 9600;
    private static final int PAGE_SIZE = 40_960; // Keep the previous cursor span in beats.
    private static final int SETTLE = 70;
    private static final int READBACK_ATTEMPTS = 3;
    private static final double DURATION_EPSILON = 0.000001;
    private static final double VELOCITY_EPSILON = 0.00001;

    record Request(String action, String token, List<Edit> notes) {}
    record Edit(double start, double velocity) {}
    record Note(double start, double length, int pitch, int channel, double velocity) {}
    record Snapshot(String token, String name, double loopStart, double loopLength, double length, List<Note> notes) {}
    record Status(boolean selected, String name, String token, boolean targetSelected, boolean targetPinned) {}
    private record Cell(int tick, int pitch, int channel) {}
    private record Voice(int pitch, int channel) {}
    private enum WriteKind { MOVE, DURATION, VELOCITY }
    private record Change(int index, Note before, Note after) {
        Cell from() { return cell(before.start(), before); }
        Cell to() { return cell(after.start(), after); }
        boolean moves() { return !from().equals(to()); }
        WriteKind kind() {
            if (moves()) return WriteKind.MOVE;
            return before.length() != after.length() ? WriteKind.DURATION : WriteKind.VELOCITY;
        }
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
                    checkDurationsRestored();
                    release();
                    reply.complete(status());
                }
                case "abandon" -> {
                    checkSession(request.token());
                    if (hasPinnedTarget()) {
                        throw new IllegalStateException("The original Launcher clip is still pinned. Use Cancel to restore it.");
                    }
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
        boolean pinned = hasPinnedTarget();
        return new Status(available, available ? selectedName.get() : "", original == null ? null : original.token(),
                available && pinned && sameSlot.get(), pinned);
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
                Note moved = new Note(destination.tick() / (double) TICKS_PER_BEAT,
                        from.length(), from.pitch(), from.channel(), from.velocity());
                planned.add(new Change(i, from, moved));
            }
        }
        // Move the leading note in each direction first to avoid running into notes in its own lane.
        planned.sort(Comparator
                .comparingInt((Change movement) -> movement.to().tick() < movement.from().tick() ? 0 : 1)
                .thenComparingInt(movement -> movement.to().tick() < movement.from().tick()
                        ? movement.from().tick() : -movement.from().tick()));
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
        writeNext(planWrites(ordered, desired), 0, cancel, reply);
    }

    private List<Change> planWrites(List<Change> moves, List<Edit> desired) {
        var changes = new ArrayList<Change>();
        var staged = new ArrayList<>(current);
        if (!moves.isEmpty()) {
            // moveStep can shorten notes of the same pitch and channel, even if those notes do not move.
            double[] safeLengths = lengthsForMoves(moves);
            for (int i = 0; i < safeLengths.length; i++) {
                planLength(changes, staged, i, safeLengths[i]);
            }
            for (Change move : moves) {
                Note before = staged.get(move.index());
                Note after = new Note(move.after().start(), before.length(), before.pitch(), before.channel(), before.velocity());
                changes.add(new Change(move.index(), before, after));
                staged.set(move.index(), after);
            }
        }
        var velocities = new ArrayList<Change>();
        for (int i = 0; i < staged.size(); i++) {
            // Also restore lengths left temporarily shortened by an interrupted Preview.
            planLength(changes, staged, i, original.notes().get(i).length());
            Note before = staged.get(i);
            double velocity = desired.get(i).velocity();
            if (!sameVelocity(before.velocity(), velocity)) {
                velocities.add(new Change(i, before,
                        new Note(before.start(), before.length(), before.pitch(), before.channel(), velocity)));
            }
        }
        velocities.sort(Comparator.comparingDouble(change -> change.before().start()));
        changes.addAll(velocities);
        return changes;
    }

    private double[] lengthsForMoves(List<Change> moves) {
        var byVoice = new HashMap<Voice, TreeMap<Integer, Integer>>();
        double[] lengths = new double[current.size()];
        int maxLengthTicks = 0;
        for (int i = 0; i < current.size(); i++) {
            Note note = current.get(i);
            byVoice.computeIfAbsent(new Voice(note.pitch(), note.channel()), voice -> new TreeMap<>())
                    .put(cell(note.start(), note).tick(), i);
            lengths[i] = note.length();
            maxLengthTicks = Math.max(maxLengthTicks, (int) Math.ceil(note.length() * TICKS_PER_BEAT));
        }
        for (Change move : moves) {
            var lane = byVoice.get(new Voice(move.before().pitch(), move.before().channel()));
            int source = move.from().tick();
            int destination = move.to().tick();
            // A Preview may already have restored lengths over neighboring note starts.
            limitOverlaps(lane, lengths, maxLengthTicks, source, move.index());
            lane.remove(source);
            limitOverlaps(lane, lengths, maxLengthTicks, destination, move.index());
            lane.put(destination, move.index());
        }
        return lengths;
    }

    private static void limitOverlaps(TreeMap<Integer, Integer> lane, double[] lengths, int maxLengthTicks,
                                      int tick, int index) {
        Integer next = lane.higherKey(tick);
        if (next != null) {
            lengths[index] = Math.min(lengths[index], (next - tick) / (double) TICKS_PER_BEAT);
        }
        for (var previous : lane.subMap(tick - maxLengthTicks, true, tick, false).entrySet()) {
            int earlier = previous.getValue();
            lengths[earlier] = Math.min(lengths[earlier], (tick - previous.getKey()) / (double) TICKS_PER_BEAT);
        }
    }

    private static void planLength(List<Change> changes, List<Note> staged, int index, double length) {
        Note before = staged.get(index);
        if (!sameDuration(before.length(), length)) {
            Note after = new Note(before.start(), length, before.pitch(), before.channel(), before.velocity());
            changes.add(new Change(index, before, after));
            staged.set(index, after);
        }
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
        WriteKind kind = changes.get(start).kind();
        int end = start;
        // Only independent writes can share a readback. A move into another move's source needs a fresh view.
        while (end < changes.size()) {
            Change change = changes.get(end);
            if (kind != change.kind() || !fits(change, windowStart)
                    || touched.contains(change.from()) || touched.contains(change.to())) {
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
        pending.add(change);
        Cell from = change.from();
        switch (change.kind()) {
            case MOVE -> target.moveStep(from.channel(), from.tick() - viewStart, from.pitch(), change.to().tick() - from.tick(), 0);
            case DURATION -> step(from).setDuration(change.after().length());
            case VELOCITY -> step(from).setVelocity(change.after().velocity() / 127);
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

    private static boolean sameDuration(double first, double second) {
        return Math.abs(first - second) <= DURATION_EPSILON;
    }

    private static boolean matches(NoteStep step, Note note) {
        return isNote(step) && sameDuration(step.duration(), note.length())
                && sameVelocity(step.velocity() * 127, note.velocity());
    }

    private void checkDurationsRestored() {
        String message = "Some note lengths still need to be restored. Retry Preview or use Cancel.";
        if (pending.stream().anyMatch(change -> change.kind() == WriteKind.DURATION)) {
            throw new IllegalStateException(message);
        }
        for (int i = 0; i < current.size(); i++) {
            if (!sameDuration(current.get(i).length(), original.notes().get(i).length())) {
                throw new IllegalStateException(message);
            }
        }
    }

    private void checkTarget(boolean restoring) {
        checkPinned();
        if (!restoring && (!sameSlot.get() || !selectedSlot.get())) {
            throw new IllegalStateException("The original Launcher clip is no longer selected.");
        }
    }

    private void checkPinned() {
        if (!hasPinnedTarget()) {
            throw new IllegalStateException("Bitwig no longer has the original Launcher clip pinned.");
        }
    }

    private boolean hasPinnedTarget() {
        return target.exists().get() && target.isPinned().get();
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
