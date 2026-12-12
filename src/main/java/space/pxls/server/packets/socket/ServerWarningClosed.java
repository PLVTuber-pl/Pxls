package space.pxls.server.packets.socket;

/**
 * PLVTuber: a warning was confirmed in another tab or taken back by staff, so open tabs stop
 * showing it.
 */
public class ServerWarningClosed {
    public String type = "warning_closed";
    public int id;

    public ServerWarningClosed(int id) {
        this.id = id;
    }

    public String getType() {
        return type;
    }
}
