package space.pxls.server.packets.socket;

/**
 * PLVTuber: sent to staff when a report is claimed, released, closed or reopened, so every
 * open mod panel shows the same state and the open-report count stays right.
 */
public class ServerReportUpdated {
    private final String type = "report_updated";
    private final String kind;
    private final int id;
    private final int openCount;

    public ServerReportUpdated(String kind, int id, int openCount) {
        this.kind = kind;
        this.id = id;
        this.openCount = openCount;
    }
}
