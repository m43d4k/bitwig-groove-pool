package groovepool.probe;

import java.util.UUID;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import com.bitwig.extension.api.PlatformType;
import com.bitwig.extension.callback.BooleanValueChangedCallback;
import com.bitwig.extension.controller.AutoDetectionMidiPortNamesList;
import com.bitwig.extension.controller.ControllerExtension;
import com.bitwig.extension.controller.ControllerExtensionDefinition;
import com.bitwig.extension.controller.api.Clip;
import com.bitwig.extension.controller.api.ControllerHost;
import com.bitwig.extension.controller.api.CursorClip;
import com.bitwig.extension.controller.api.NoteStep;
import com.bitwig.extension.controller.api.PinnableCursorClip;

public final class ProbeDefinition extends ControllerExtensionDefinition {
    @Override public String getName() { return "Groove Pool API Probe"; }
    @Override public String getHardwareVendor() { return "Groove Pool"; }
    @Override public String getHardwareModel() { return getName(); }
    @Override public String getAuthor() { return "Groove Pool"; }
    @Override public String getVersion() { return "0.7"; }
    @Override public UUID getId() { return UUID.fromString("cf3542e2-5092-4d05-bfb6-49937e55cfa2"); }
    @Override public int getRequiredAPIVersion() { return 16; }
    @Override public int getNumMidiInPorts() { return 0; }
    @Override public int getNumMidiOutPorts() { return 0; }
    @Override public void listAutoDetectionMidiPortNames(AutoDetectionMidiPortNamesList ports, PlatformType platform) {}

    @Override
    public ControllerExtension createInstance(ControllerHost host) {
        return new Probe(this, host);
    }

    private static final class Probe extends ControllerExtension {
        private static final int STEPS = 1024;
        private static final int ORIGINAL = 17;
        private static final int MOVED = 28;
        private static final int MARKER = 239;
        private static final int MARKER_PITCH = 64;
        private static final int PITCH = 60;
        private static final int CHANNEL = 2;
        private static final double TEST_VELOCITY = 0.25;

        private final ControllerHost host;
        private Path report;
        private boolean running;

        Probe(ProbeDefinition definition, ControllerHost host) {
            super(definition, host);
            this.host = host;
        }

        @Override
        public void init() {
            try {
                report = Files.createTempFile(Path.of("/tmp"), "groove-pool-api-probe-", ".log");
            } catch (IOException error) {
                throw new IllegalStateException("Cannot create the probe report", error);
            }
            var arranger = host.createArrangerCursorClip(STEPS, 128);
            addControls("Arranger", arranger);
            addArrangerIdentityControl(arranger);
            var launcher = host.createLauncherCursorClip(STEPS, 128);
            addControls("Launcher", launcher);
            addLauncherIdentityControls(launcher);
            output("Bitwig " + host.getHostVersion() + " API " + host.getHostApiVersion());
        }

        private void addArrangerIdentityControl(Clip selected) {
            var secondCursor = host.createArrangerCursorClip(1, 1);
            var sameClip = selected.createEqualsValue(secondCursor);
            var trackPosition = selected.getTrack().position();
            var playStart = selected.getPlayStart();
            var playStop = selected.getPlayStop();
            var transportStart = host.createTransport().playStartPosition();
            sameClip.markInterested();
            trackPosition.markInterested();
            playStart.markInterested();
            playStop.markInterested();
            transportStart.markInterested();

            int[] noteEvents = {0};
            selected.addNoteStepObserver(step -> noteEvents[0]++);
            host.getPreferences().getSignalSetting("Snapshot", "Arranger identity", "Inspect")
                    .addSignalObserver(() -> {
                        output("Arranger identity cursorClip=" + (selected instanceof CursorClip)
                                + " sameCursorTarget=" + sameClip.get() + " track=" + trackPosition.get()
                                + " playRange=" + playStart.get() + ".." + playStop.get()
                                + " transportStart=" + transportStart.get() + " noteEvents=" + noteEvents[0]);
                        noteEvents[0] = 0;
                        read("Arranger identity", selected);
                    });
        }

        private void addLauncherIdentityControls(Clip selected) {
            var track = host.createCursorTrack("probe-track", "Probe Track", 0, 8, true);
            var pinned = track.createLauncherCursorClip("probe-clip", "Probe Clip", STEPS, 128);
            pinned.setStepSize(1.0 / 960);
            pinned.scrollToKey(0);
            pinned.scrollToStep(0);
            pinned.addNoteStepObserver(step -> {});
            var same = pinned.createEqualsValue(selected);
            var pinnedSlot = pinned.clipLauncherSlot();
            var sameSlot = pinnedSlot.createEqualsValue(selected.clipLauncherSlot());
            pinned.exists().markInterested();
            pinned.isPinned().markInterested();
            same.markInterested();
            sameSlot.markInterested();
            pinnedSlot.isSelected().markInterested();
            int[] contentEvents = {0};
            pinnedSlot.hasContent().addValueObserver((BooleanValueChangedCallback) present -> contentEvents[0]++);

            var settings = host.getPreferences();
            settings.getSignalSetting("Pin target", "Launcher identity", "Pin")
                    .addSignalObserver(() -> {
                        pinned.selectClip(selected);
                        pinned.isPinned().set(true);
                    });
            settings.getSignalSetting("Compare", "Launcher identity", "Compare")
                    .addSignalObserver(() -> output("Launcher identity pinned=" + pinned.isPinned().get()
                            + " exists=" + pinned.exists().get() + " same=" + same.get()
                            + " sameSlot=" + sameSlot.get() + " pinnedSlotSelected=" + pinnedSlot.isSelected().get()
                            + " pinnedNote=" + fixtureVelocity(pinned) + " selectedNote=" + fixtureVelocity(selected)
                            + " contentEvents=" + contentEvents[0]));
            settings.getSignalSetting("Release", "Launcher identity", "Unpin")
                    .addSignalObserver(() -> pinned.isPinned().set(false));
            settings.getSignalSetting("Change test note", "Launcher identity", "Toggle velocity")
                    .addSignalObserver(() -> {
                        if (fixturePresent(selected) && isOn(target(selected, ORIGINAL))) {
                            var note = target(selected, ORIGINAL);
                            note.setVelocity(equal(note.velocity(), TEST_VELOCITY) ? 96.0 / 127 : TEST_VELOCITY);
                        }
                    });
        }

        private static double fixtureVelocity(Clip clip) {
            return fixturePresent(clip) && isOn(target(clip, ORIGINAL)) ? target(clip, ORIGINAL).velocity() : -1;
        }

        private void addControls(String area, Clip clip) {
            clip.exists().markInterested();
            clip.getLoopStart().markInterested();
            clip.getLoopLength().markInterested();
            clip.setStepSize(1.0 / 960);
            clip.scrollToKey(0);
            clip.scrollToStep(0);
            clip.addNoteStepObserver(step -> {});

            var settings = host.getPreferences();
            settings.getSignalSetting("Test fixture", area, "Seed " + area)
                    .addSignalObserver(() -> seed(area, clip));
            settings.getSignalSetting("Snapshot", area, "Read " + area)
                    .addSignalObserver(() -> read(area, clip));
            settings.getSignalSetting("Round trip", area, "Test " + area)
                    .addSignalObserver(() -> roundTrip(area, clip));
        }

        private void seed(String area, Clip clip) {
            if (running || !clip.exists().get() || isOn(target(clip, ORIGINAL))
                    || isOn(target(clip, MOVED)) || isOn(clip.getStep(0, MARKER, MARKER_PITCH))) {
                output(area + " refused: select an empty test clip");
                return;
            }
            clip.setStep(CHANNEL, ORIGINAL, PITCH, 96, 80.0 / 960);
            clip.setStep(0, MARKER, MARKER_PITCH, 88, 80.0 / 960);
            host.scheduleTask(() -> read(area + " seeded", clip), 200);
        }

        private void read(String area, Clip clip) {
            var notes = new StringBuilder();
            if (clip.exists().get()) {
                for (int tick = 0; tick < 480; tick++) {
                    describeIfPresent(notes, clip.getStep(CHANNEL, tick, PITCH));
                    describeIfPresent(notes, clip.getStep(0, tick, MARKER_PITCH));
                }
            }
            output(area + " exists=" + clip.exists().get() + " pinnable="
                    + (clip instanceof PinnableCursorClip) + " loop=" + clip.getLoopStart().get()
                    + "+" + clip.getLoopLength().get() + " notes " + notes);
        }

        private static void describeIfPresent(StringBuilder notes, NoteStep step) {
            if (isOn(step)) {
                notes.append(String.format(java.util.Locale.ROOT, "[%d:%d ch%d length=%.7f vel=%.6f] ",
                        step.x(), step.y(), step.channel(), step.duration(), step.velocity()));
            }
        }

        private void roundTrip(String area, Clip clip) {
            if (running) {
                output("A round trip is already running");
                return;
            }
            var original = target(clip, ORIGINAL);
            if (!fixturePresent(clip) || !isOn(original) || isOn(target(clip, MOVED))) {
                output(area + " refused: expected the probe fixture at ticks 17 and 239");
                read(area, clip);
                return;
            }

            running = true;
            read(area + " before", clip);
            double originalVelocity = original.velocity();
            double originalDuration = original.duration();
            original.setVelocity(TEST_VELOCITY);
            host.scheduleTask(() -> {
                var changed = target(clip, ORIGINAL);
                if (!fixturePresent(clip) || !isOn(changed)) {
                    finish(area, "target unavailable after velocity change");
                    return;
                }
                boolean velocityOnly = equal(changed.velocity(), TEST_VELOCITY)
                        && equal(changed.duration(), originalDuration);
                read(area + " velocity only (" + velocityOnly + ")", clip);
                clip.moveStep(CHANNEL, ORIGINAL, PITCH, MOVED - ORIGINAL, 0);
                host.scheduleTask(() -> restore(area, clip, originalVelocity, originalDuration), 200);
            }, 200);
        }

        private void restore(String area, Clip clip, double velocity, double duration) {
            if (!fixturePresent(clip)) {
                finish(area, "target unavailable before restoration");
                return;
            }
            var moved = target(clip, MOVED);
            boolean movement = isOn(moved) && !isOn(target(clip, ORIGINAL));
            read(area + " move (" + movement + ")", clip);
            if (movement) {
                clip.moveStep(CHANNEL, MOVED, PITCH, ORIGINAL - MOVED, 0);
            }
            host.scheduleTask(() -> {
                var restored = target(clip, ORIGINAL);
                if (!fixturePresent(clip) || !isOn(restored)) {
                    finish(area, "position did not restore");
                    return;
                }
                restored.setVelocity(velocity);
                host.scheduleTask(() -> {
                    var note = target(clip, ORIGINAL);
                    boolean restoredOriginal = fixturePresent(clip) && isOn(note)
                            && !isOn(target(clip, MOVED)) && equal(note.velocity(), velocity)
                            && equal(note.duration(), duration);
                    read(area + " restored", clip);
                    finish(area, "move=" + movement + " restore=" + restoredOriginal);
                }, 200);
            }, 200);
        }

        private static boolean fixturePresent(Clip clip) {
            return clip.exists().get() && isOn(clip.getStep(0, MARKER, MARKER_PITCH));
        }

        private static NoteStep target(Clip clip, int tick) {
            return clip.getStep(CHANNEL, tick, PITCH);
        }

        private static boolean isOn(NoteStep step) {
            return step.state().name().equals("NoteOn");
        }

        private static boolean equal(double actual, double expected) {
            return Math.abs(actual - expected) <= 0.000001;
        }

        private void finish(String area, String detail) {
            running = false;
            output(area + " result " + detail);
            host.showPopupNotification(area + " probe: " + detail);
        }

        private void output(String message) {
            host.println("[Groove Pool API Probe] " + message);
            try {
                Files.writeString(report, message + System.lineSeparator(), StandardOpenOption.APPEND);
            } catch (IOException error) {
                throw new IllegalStateException("Cannot write the probe report", error);
            }
        }

        @Override public void exit() {}
        @Override public void flush() {}
    }
}
