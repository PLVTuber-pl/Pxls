package space.pxls.server.packets.socket;

import space.pxls.data.DBReportFeedback;

import java.util.List;

/**
 * PLVTuber: answers to the player's reports. Sent when staff close a report while the
 * reporter is online, and on connect for answers the player has not dismissed yet.
 */
public class ServerReportFeedback {
    public String type = "report_feedback";
    public List<DBReportFeedback> reports;

    public ServerReportFeedback(List<DBReportFeedback> reports) {
        this.reports = reports;
    }

    public String getType() {
        return type;
    }
}
