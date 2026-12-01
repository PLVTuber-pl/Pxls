package space.pxls.server.packets.socket;

import java.util.List;

/**
 * PLVTuber: cursor positions that changed since the last batch, and ids of cursors that
 * went away. The first batch after connecting holds every visible cursor.
 */
public class ServerCursors {
    public String type = "cursors";
    public List<Cursor> cursors;
    public List<Integer> gone;

    public ServerCursors(List<Cursor> cursors, List<Integer> gone) {
        this.cursors = cursors;
        this.gone = gone;
    }

    public static class Cursor {
        public int id;
        public String name;
        public int x;
        public int y;
        /** The player's displayed faction tag, or null. */
        public String tag;
        /** That faction's colour (RGB int), or null. */
        public Integer tagColor;

        public Cursor(int id, String name, int x, int y, String tag, Integer tagColor) {
            this.id = id;
            this.name = name;
            this.x = x;
            this.y = y;
            this.tag = tag;
            this.tagColor = tagColor;
        }
    }
}
