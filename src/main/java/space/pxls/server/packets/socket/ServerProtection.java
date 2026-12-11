package space.pxls.server.packets.socket;

import space.pxls.protection.ProtectionManager;

import java.util.List;

/** PLVTuber: the protected works changed (added, removed, lapsed); clients refresh outlines. */
public class ServerProtection {
    public String type = "protection";
    public List<ProtectionManager.Summary> works;

    public ServerProtection(List<ProtectionManager.Summary> works) {
        this.works = works;
    }

    public String getType() {
        return type;
    }
}
