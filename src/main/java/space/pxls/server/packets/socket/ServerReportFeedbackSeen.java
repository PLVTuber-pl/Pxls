package space.pxls.server.packets.socket;

/**
 * PLVTuber: the player dismissed an answer (kind null: all of them) in one tab, so their
 * other open tabs close the same notice.
 */
public class ServerReportFeedbackSeen {
    public String type = "report_feedback_seen";
    public String kind;
    public Integer id;

    public ServerReportFeedbackSeen(String kind, Integer id) {
        this.kind = kind;
        this.id = id;
    }

    public String getType() {
        return type;
    }
}
