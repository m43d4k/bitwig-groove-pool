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
import java.util.function.Consumer;

import com.bitwig.extension.callback.BooleanValueChangedCallback;
import com.bitwig.extension.callback.StringValueChangedCallback;
import com.bitwig.extension.controller.api.BooleanValue;
import com.bitwig.extension.controller.api.Clip;
import com.bitwig.extension.controller.api.ClipLauncherSlot;
import com.bitwig.extension.controller.api.ClipLauncherSlotBank;
import com.bitwig.extension.controller.api.ControllerHost;
import com.bitwig.extension.controller.api.CursorTrack;
import com.bitwig.extension.controller.api.IntegerValue;
import com.bitwig.extension.controller.api.NoteStep;
import com.bitwig.extension.controller.api.PinnableCursorClip;
import com.bitwig.extension.controller.api.StringValue;

final class LauncherEditing {
    private static final int TICKS_PER_BEAT = 9600;
    private static final int PAGE_SIZE = 40_960; // Keep the previous cursor span in beats.
    private static final int SETTLE = 70;
    private static final int READBACK_ATTEMPTS = 3;
    private static final int SLOT_PAGE_SIZE = 8;
    private static final int PREPARE_TIMEOUT = 15_000;
    private static final double DURATION_EPSILON = 0.000001;
    private static final double VELOCITY_EPSILON = 0.00001;

    record Request(String action, String token, String groove, List<Edit> notes) {}
    record Edit(double start, double velocity) {}
    record Note(double start, double length, int pitch, int channel, double velocity) {}
    record Snapshot(String token, String name, double loopStart, double loopLength, double length, List<Note> notes) {}
    record Status(boolean selected, String name) {}
    private record Slot(ClipLauncherSlot value, BooleanValue selected, BooleanValue targeted) {}
    private record Destination(Slot slot, int scene, String name) {}
    private record WritePlan(List<Change> timingWrites, List<Note> positions, List<Edit> edits) {}
    private record Cell(int tick, int pitch, int channel) {}
    private record Voice(int pitch, int channel) {}
    private record NoteEnd(Cell cell, double end) {}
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
    private final ControllerHost host;
    private final Clip selected;
    private final PinnableCursorClip target;
    private final CursorTrack track;
    private final ClipLauncherSlotBank slots;
    private final List<Slot> slotPage;
    private final ClipLauncherSlot selectedSlot;
    private final ClipLauncherSlot targetSlot;
    private final BooleanValue slotSelected;
    private final StringValue selectedName;
    private final BooleanValue sameSlot;
    private final IntegerValue selectedScene;
    private final Set<Cell> notesInPage = new HashSet<>();
    private Snapshot original;
    private Destination destination;
    private int sourceScene;
    private int viewStart;

    LauncherEditing(ControllerHost host) {
        this.host = host;
        selected = host.createLauncherCursorClip(1, 1);
        selectedSlot = selected.clipLauncherSlot();
        slotSelected = selectedSlot.isSelected();
        selectedName = selectedSlot.name();
        selectedScene = selectedSlot.sceneIndex();
        track = host.createCursorTrack("groove-pool-track", "Groove Pool Track", 0, SLOT_PAGE_SIZE, false);
        slots = track.clipLauncherSlotBank();
        target = track.createLauncherCursorClip("groove-pool-clip", "Groove Pool Clip", PAGE_SIZE, 128);
        targetSlot = target.clipLauncherSlot();
        sameSlot = targetSlot.createEqualsValue(selectedSlot);
        slotPage = new ArrayList<>(SLOT_PAGE_SIZE);
        for (int i = 0; i < SLOT_PAGE_SIZE; i++) {
            var slot = (ClipLauncherSlot) slots.getItemAt(i);
            var matchesSelection = slot.createEqualsValue(selectedSlot);
            var matchesTarget = slot.createEqualsValue(targetSlot);
            slot.sceneIndex().markInterested();
            slot.hasContent().markInterested();
            slot.name().markInterested();
            matchesSelection.markInterested();
            matchesTarget.markInterested();
            slotPage.add(new Slot(slot, matchesSelection, matchesTarget));
        }

        selected.exists().markInterested();
        slotSelected.markInterested();
        selectedName.markInterested();
        selectedScene.markInterested();
        sameSlot.markInterested();
        track.isPinned().markInterested();
        slots.scrollPosition().markInterested();
        slots.itemCount().markInterested();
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
                case "prepare" -> prepare(reply);
                case "apply" -> apply(request, reply);
                default -> throw new IllegalArgumentException("Unknown edit request.");
            }
        });
    }

    void observeStatus(Runnable changed) {
        var booleanChanged = (BooleanValueChangedCallback) value -> changed.run();
        selected.exists().addValueObserver(booleanChanged);
        slotSelected.addValueObserver(booleanChanged);
        selectedName.addValueObserver((StringValueChangedCallback) value -> changed.run());
    }

    Status status() {
        boolean available = selected.exists().get() && slotSelected.get();
        return new Status(available, available ? selectedName.get() : "");
    }

    private void prepare(CompletableFuture<Object> reply) {
        if (original != null) {
            release();
        }
        if (!status().selected()) {
            throw new IllegalStateException("Select a Launcher MIDI clip in Bitwig.");
        }
        reply.whenComplete((snapshot, error) -> {
            if (error != null) {
                release();
            }
        });
        sourceScene = selectedScene.get();
        String name = selectedName.get();
        track.selectChannel(selected.getTrack());
        track.isPinned().set(true);
        target.selectClip(selected);
        target.isPinned().set(true);
        target.scrollToStep(0);
        viewStart = 0;
        later(reply, () -> {
            checkSource();
            double loopStart = target.getLoopStart().get();
            double loopLength = target.getLoopLength().get();
            double playStop = target.getPlayStop().get();
            int lastStep = lastStep(loopStart, loopLength, playStop);
            readPages(lastStep, new ArrayList<>(), this::checkSource, reply, notes -> {
                var snapshot = new Snapshot(UUID.randomUUID().toString(), name, loopStart, loopLength, playStop, notes);
                original = snapshot;
                host.scheduleTask(() -> {
                    if (original == snapshot) {
                        release();
                    }
                }, PREPARE_TIMEOUT);
                reply.complete(snapshot);
            });
        });
    }

    private int lastStep(double loopStart, double loopLength, double playStop) {
        double end = Math.max(playStop, loopStart + loopLength);
        if (!Double.isFinite(end) || !Double.isFinite(loopStart) || end <= 0 || end * TICKS_PER_BEAT >= Integer.MAX_VALUE
                || loopStart < 0 || target.getPlayStart().get() < 0) {
            throw new IllegalStateException("The selected clip has an unsupported time range.");
        }
        return Math.max(0, (int) Math.ceil(end * TICKS_PER_BEAT) - 1);
    }

    private void readPages(int lastStep, ArrayList<Note> all, Runnable checkClip, CompletableFuture<Object> reply,
                           Consumer<List<Note>> complete) {
        checkClip.run();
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
                    () -> readPages(lastStep, all, checkClip, reply, complete));
            return;
        }
        if (all.isEmpty()) {
            throw new IllegalStateException("The selected Launcher clip has no editable MIDI notes.");
        }
        all.sort(Comparator.comparingDouble(Note::start).thenComparingInt(Note::pitch).thenComparingInt(Note::channel));
        complete.accept(List.copyOf(all));
    }

    private void onStep(NoteStep step) {
        Cell cell = new Cell(step.x(), step.y(), step.channel());
        if (isNote(step)) {
            notesInPage.add(cell);
        } else {
            notesInPage.remove(cell);
        }
    }

    private void apply(Request request, CompletableFuture<Object> reply) {
        if (original == null || !original.token().equals(request.token())) {
            throw new IllegalStateException("The selected clip could not be prepared. Press Apply again.");
        }
        Snapshot source = original;
        original = null;
        var result = new CompletableFuture<Object>();
        result.whenComplete((name, error) -> {
            Destination copy = destination;
            boolean restoringSelection = release();
            Runnable complete = () -> {
                if (error == null) {
                    reply.complete(name);
                } else if (copy != null) {
                    reply.completeExceptionally(new IllegalStateException(error.getMessage()
                            + "\nA new clip may remain in the Launcher.", error));
                } else {
                    reply.completeExceptionally(error);
                }
            };
            if (restoringSelection) {
                later(reply, () -> waitForSourceSelection(READBACK_ATTEMPTS, reply, complete));
            } else {
                complete.run();
            }
        });
        run(result, () -> {
            checkSource();
            if (request.groove() == null || request.groove().isBlank()) {
                throw new IllegalArgumentException("The groove name is empty.");
            }
            var writes = planWrites(request.notes(), source.notes());
            var names = new HashSet<String>();
            int count = slots.itemCount().get();
            if (sourceScene >= count) {
                throw new IllegalStateException("Could not find the original clip in its Launcher track.");
            }
            scanSlots(source, writes, request.groove(), 0, count, -1, names, result);
        });
    }

    private void scanSlots(Snapshot source, WritePlan writes, String groove, int next, int count, int empty,
                           Set<String> names, CompletableFuture<Object> reply) {
        atSlot(next, reply, () -> {
            checkSource();
            if (slots.itemCount().get() != count) {
                throw new IllegalStateException("The Launcher scenes changed during Apply.");
            }
            slotAt(next);
            int end = Math.min(count, slots.scrollPosition().get() + SLOT_PAGE_SIZE);
            int firstEmpty = empty;
            for (int scene = next; scene < end; scene++) {
                Slot slot = slotAt(scene);
                if (scene == sourceScene && !slot.selected().get()) {
                    throw new IllegalStateException("Could not identify the original clip's Launcher track.");
                }
                if (slot.value().hasContent().get()) {
                    names.add(slot.value().name().get());
                } else if (firstEmpty < 0 && scene != sourceScene) {
                    firstEmpty = scene;
                }
            }
            if (end < count) {
                scanSlots(source, writes, groove, end, count, firstEmpty, names, reply);
                return;
            }
            if (firstEmpty < 0) {
                throw new IllegalStateException("This track has no empty Launcher slot.");
            }
            int scene = firstEmpty;
            String name = copyName(source.name(), groove, names);
            atSlot(scene, reply, () -> copyTo(source, writes, scene, name, reply));
        });
    }

    private static String copyName(String source, String groove, Set<String> names) {
        String base = source.isBlank() ? groove : source + " · " + groove;
        String name = base;
        for (int suffix = 2; names.contains(name); suffix++) {
            name = base + " (" + suffix + ")";
        }
        return name;
    }

    private void atSlot(int scene, CompletableFuture<Object> reply, Runnable action) {
        int start = slots.scrollPosition().get();
        if (start <= scene && scene - start < SLOT_PAGE_SIZE) {
            action.run();
        } else {
            slots.scrollPosition().set(scene);
            later(reply, action);
        }
    }

    private Slot slotAt(int scene) {
        int index = scene - slots.scrollPosition().get();
        if (index < 0 || index >= SLOT_PAGE_SIZE || slotPage.get(index).value().sceneIndex().get() != scene) {
            throw new IllegalStateException("Could not locate the requested Launcher slot.");
        }
        return slotPage.get(index);
    }

    private void copyTo(Snapshot source, WritePlan writes, int scene, String name, CompletableFuture<Object> reply) {
        checkSource();
        Slot slot = slotAt(scene);
        if (scene >= slots.itemCount().get() || slot.value().hasContent().get() || slot.selected().get()) {
            throw new IllegalStateException("The destination Launcher slot is no longer empty.");
        }
        destination = new Destination(slot, scene, name);
        slot.value().replaceInsertionPoint().copySlotsOrScenes(targetSlot);
        later(reply, () -> {
            checkPinned();
            if (!track.isPinned().get() || slotAt(scene) != slot || !slot.value().hasContent().get()) {
                throw new IllegalStateException("Bitwig did not confirm the Launcher copy.");
            }
            if (!sourceSelected() && !slot.selected().get()) {
                throw new IllegalStateException("The Launcher selection changed during Apply.");
            }
            target.isPinned().set(false);
            if (!slot.selected().get()) {
                slot.value().select();
            }
            later(reply, () -> {
                if (!track.isPinned().get() || slotAt(scene) != slot || !slot.selected().get()) {
                    throw new IllegalStateException("Could not select the new Launcher clip.");
                }
                target.selectClip(selected);
                target.isPinned().set(true);
                target.scrollToStep(0);
                viewStart = 0;
                later(reply, () -> writeCopy(source, writes, reply));
            });
        });
    }

    private void writeCopy(Snapshot source, WritePlan writes, CompletableFuture<Object> reply) {
        checkCopy();
        double loopStart = target.getLoopStart().get();
        double loopLength = target.getLoopLength().get();
        double playStop = target.getPlayStop().get();
        if (loopStart != source.loopStart() || loopLength != source.loopLength() || playStop != source.length()) {
            throw new IllegalStateException("The copied clip's time range differs from the source.");
        }
        readPages(lastStep(loopStart, loopLength, playStop), new ArrayList<>(), this::checkCopy, reply, notes -> {
            if (!notes.equals(source.notes())) {
                throw new IllegalStateException("The copied clip's notes differ from the source snapshot.");
            }
            target.setName(destination.name());
            later(reply, () -> {
                checkCopy();
                if (!destination.name().equals(destination.slot().value().name().get())) {
                    throw new IllegalStateException("Bitwig did not confirm the copied clip's name.");
                }
                writeNext(writes.timingWrites(), 0, reply, () -> finishCopy(source, writes, reply));
            });
        });
    }

    private WritePlan planWrites(List<Edit> desired, List<Note> current) {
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
        return planWrites(ordered, desired, current);
    }

    private WritePlan planWrites(List<Change> moves, List<Edit> desired, List<Note> current) {
        var changes = new ArrayList<Change>();
        var staged = new ArrayList<>(current);
        if (!moves.isEmpty()) {
            // moveStep can shorten notes of the same pitch and channel, even if those notes do not move.
            double[] safeLengths = lengthsForMoves(moves, current);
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
        return new WritePlan(changes, staged, desired);
    }

    private void finishCopy(Snapshot source, WritePlan plan, CompletableFuture<Object> reply) {
        if (plan.timingWrites().isEmpty()) {
            writeFinishingChanges(source, plan, source.notes(), reply);
            return;
        }
        // Bitwig can change lengths on both moved notes and their neighbors.
        int end = lastStep(source.loopStart(), source.loopLength(), source.length());
        for (Note note : plan.positions()) {
            end = Math.max(end, cell(note.start(), note).tick());
        }
        int last = end;
        showWindow(0, reply, () -> readPages(last, new ArrayList<>(), this::checkCopy, reply,
                notes -> writeFinishingChanges(source, plan, notes, reply)));
    }

    private void writeFinishingChanges(Snapshot source, WritePlan plan, List<Note> observed,
                                       CompletableFuture<Object> reply) {
        var indices = new HashMap<Cell, Integer>();
        for (int i = 0; i < plan.positions().size(); i++) {
            Note note = plan.positions().get(i);
            indices.put(cell(note.start(), note), i);
        }
        if (observed.size() != indices.size()) {
            throw new IllegalStateException("The copied clip's notes changed during Apply.");
        }
        var overlaps = new HashSet<Cell>();
        var latestEnds = new HashMap<Voice, NoteEnd>();
        for (Note note : observed) {
            Cell cell = cell(note.start(), note);
            Integer index = indices.get(cell);
            if (index == null || !sameVelocity(note.velocity(), plan.positions().get(index).velocity())) {
                throw new IllegalStateException("The copied clip's notes changed during Apply.");
            }
            var voice = new Voice(cell.pitch(), cell.channel());
            NoteEnd earlier = latestEnds.get(voice);
            double end = note.start() + Math.max(note.length(), source.notes().get(index).length());
            if (earlier != null && earlier.end() - note.start() > DURATION_EPSILON) {
                overlaps.add(earlier.cell());
                overlaps.add(cell);
            }
            if (earlier == null || end > earlier.end()) {
                latestEnds.put(voice, new NoteEnd(cell, end));
            }
        }
        var durations = new ArrayList<Change>();
        var velocities = new ArrayList<Change>();
        for (Note before : observed) {
            Cell cell = cell(before.start(), before);
            int i = indices.get(cell);
            double length = source.notes().get(i).length();
            // Resizing either note in an overlap can displace a confirmed start in Bitwig.
            if (!overlaps.contains(cell) && !sameDuration(before.length(), length)) {
                Note restored = new Note(before.start(), length, before.pitch(), before.channel(), before.velocity());
                durations.add(new Change(i, before, restored));
                before = restored;
            }
            double velocity = plan.edits().get(i).velocity();
            if (!sameVelocity(before.velocity(), velocity)) {
                velocities.add(new Change(i, before,
                        new Note(before.start(), before.length(), before.pitch(), before.channel(), velocity)));
            }
        }
        velocities.sort(Comparator.comparingDouble(change -> change.before().start()));
        durations.addAll(velocities);
        writeNext(durations, 0, reply, () -> reply.complete(destination.name()));
    }

    private double[] lengthsForMoves(List<Change> moves, List<Note> current) {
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
            // The source clip can already contain overlapping notes.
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

    private void writeNext(List<Change> changes, int index, CompletableFuture<Object> reply, Runnable complete) {
        if (index == changes.size()) {
            checkCopy();
            complete.run();
            return;
        }
        Change first = changes.get(index);
        int windowStart = fits(first, viewStart) ? viewStart : windowStart(first);
        int end = batchEnd(changes, index, windowStart);
        showWindow(windowStart, reply, () -> {
            checkCopy();
            List<Change> batch = changes.subList(index, end);
            for (Change change : batch) {
                if (change.moves() && isNote(step(change.to()))) {
                    throw new IllegalStateException("A destination step is occupied. No note at that step was overwritten.");
                }
                if (!matches(step(change.from()), change.before(), change.kind())) {
                    throw new IllegalStateException("A note changed in Bitwig. The requested edit was stopped.");
                }
            }
            for (Change change : batch) {
                checkCopy();
                issue(change);
            }
            var unconfirmed = new ArrayList<>(batch);
            later(reply, () -> confirm(unconfirmed, READBACK_ATTEMPTS, reply,
                    () -> writeNext(changes, end, reply, complete)));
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
        Cell from = change.from();
        switch (change.kind()) {
            case MOVE -> target.moveStep(from.channel(), from.tick() - viewStart, from.pitch(), change.to().tick() - from.tick(), 0);
            case DURATION -> step(from).setDuration(change.after().length());
            case VELOCITY -> step(from).setVelocity(change.after().velocity() / 127);
        }
    }

    private void confirm(List<Change> unconfirmed, int attempts, CompletableFuture<Object> reply, Runnable next) {
        checkCopy();
        unconfirmed.removeIf(change -> matches(step(change.to()), change.after(), change.kind())
                && (!change.moves() || !isNote(step(change.from()))));
        if (unconfirmed.isEmpty()) {
            next.run();
        } else if (attempts > 1) {
            later(reply, () -> confirm(unconfirmed, attempts - 1, reply, next));
        } else {
            String operation = switch (unconfirmed.getFirst().kind()) {
                case MOVE -> "position";
                case DURATION -> "length";
                case VELOCITY -> "velocity";
            };
            throw new IllegalStateException("Bitwig did not confirm a note " + operation + " change in the copy.");
        }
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

    private static boolean matches(NoteStep step, Note note, WriteKind kind) {
        return isNote(step) && sameVelocity(step.velocity() * 127, note.velocity())
                && (kind == WriteKind.MOVE || sameDuration(step.duration(), note.length()));
    }

    private void checkSource() {
        checkPinned();
        if (!track.isPinned().get() || !sourceSelected()) {
            throw new IllegalStateException("The original Launcher clip is no longer selected.");
        }
    }

    private boolean sourceSelected() {
        return sourceScene >= 0 && selectedScene.get() == sourceScene && slotSelected.get() && sameSlot.get();
    }

    private void checkCopy() {
        checkPinned();
        if (!track.isPinned().get() || slotAt(destination.scene()) != destination.slot()
                || !destination.slot().targeted().get()) {
            throw new IllegalStateException("Bitwig no longer has the new Launcher clip pinned.");
        }
    }

    private void checkPinned() {
        if (!target.exists().get() || !target.isPinned().get()) {
            throw new IllegalStateException("Bitwig lost the pinned Launcher clip.");
        }
    }

    private boolean release() {
        boolean restoreSource = destination != null && track.isPinned().get() && destination.slot().selected().get()
                && destination.slot().value().sceneIndex().get() == destination.scene();
        if (restoreSource) {
            track.selectSlot(sourceScene);
        }
        target.isPinned().set(false);
        track.isPinned().set(false);
        original = null;
        destination = null;
        return restoreSource;
    }

    private void waitForSourceSelection(int attempts, CompletableFuture<Object> reply, Runnable complete) {
        boolean restored = selectedScene.get() == sourceScene && slotSelected.get()
                && !target.isPinned().get() && !track.isPinned().get();
        if (attempts > 1 && !restored) {
            later(reply, () -> waitForSourceSelection(attempts - 1, reply, complete));
            return;
        }
        complete.run();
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
