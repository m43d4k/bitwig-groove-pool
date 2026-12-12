package groovepool;

import java.util.UUID;

import com.bitwig.extension.api.PlatformType;
import com.bitwig.extension.controller.AutoDetectionMidiPortNamesList;
import com.bitwig.extension.controller.ControllerExtension;
import com.bitwig.extension.controller.ControllerExtensionDefinition;
import com.bitwig.extension.controller.api.ControllerHost;

public final class GroovePoolDefinition extends ControllerExtensionDefinition {
    @Override public String getName() { return "Groove Pool"; }
    @Override public String getHardwareVendor() { return "Groove Pool"; }
    @Override public String getHardwareModel() { return getName(); }
    @Override public String getAuthor() { return "Groove Pool"; }
    @Override public String getVersion() { return "0.1.1"; }
    @Override public UUID getId() { return UUID.fromString("0ba0d36a-24f8-4fb0-9440-47f98f663597"); }
    @Override public int getRequiredAPIVersion() { return 25; }
    @Override public int getNumMidiInPorts() { return 0; }
    @Override public int getNumMidiOutPorts() { return 0; }

    @Override
    public void listAutoDetectionMidiPortNames(AutoDetectionMidiPortNamesList ports, PlatformType platform) {}

    @Override
    public ControllerExtension createInstance(ControllerHost host) {
        return new GroovePoolExtension(this, host);
    }
}
