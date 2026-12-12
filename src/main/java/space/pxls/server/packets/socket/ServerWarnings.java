package space.pxls.server.packets.socket;

import space.pxls.data.DBWarning;

import java.util.List;

/**
 * PLVTuber: warnings the player has not confirmed yet. Sent when staff give one while the
 * player is online, and on every connect until the player confirms it.
 */
public class ServerWarnings {
    public String type = "warnings";
    public List<DBWarning.PlayerView> warnings;

    public ServerWarnings(List<DBWarning.PlayerView> warnings) {
        this.warnings = warnings;
    }

    public String getType() {
        return type;
    }
}
