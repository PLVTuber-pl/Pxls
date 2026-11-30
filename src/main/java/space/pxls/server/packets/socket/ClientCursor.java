package space.pxls.server.packets.socket;

/** PLVTuber: where a player is pointing on the board; x or y below 0 hides the cursor. */
public class ClientCursor {
    public Integer x;
    public Integer y;

    public Integer getX() {
        return x;
    }

    public Integer getY() {
        return y;
    }
}
