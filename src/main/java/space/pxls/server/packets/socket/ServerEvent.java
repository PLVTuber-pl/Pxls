package space.pxls.server.packets.socket;

import space.pxls.event.EventWindow;

/** PLVTuber: the event window changed (e.g. staff paused or resumed placing); same shape as /info's `event`. */
public class ServerEvent {
    public String type = "event";
    public EventWindow.Info event;

    public ServerEvent(EventWindow.Info event) {
        this.event = event;
    }

    public String getType() {
        return type;
    }
}
