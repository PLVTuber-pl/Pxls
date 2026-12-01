package space.pxls.server;

import io.undertow.websockets.core.WebSocketChannel;
import space.pxls.App;
import space.pxls.server.packets.socket.ServerCursors;
import space.pxls.user.Faction;
import space.pxls.user.User;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.ConcurrentHashMap;

/**
 * PLVTuber: live cursors. Signed-in players who may place send where they point; every
 * 250 ms the latest changed positions go out to everyone in one batch, so however often a
 * client sends, each player costs at most four updates a second.
 *
 * Players who are banned or shadowbanned are never shown (a shadowbanned player must not
 * stand out to others). A cursor disappears when its player hides it, disconnects, or
 * sends nothing for 15 seconds.
 *
 * Each cursor carries the player's displayed faction tag and colour (shown as "[TAG] nick");
 * a change of displayed faction goes out with the next batch.
 */
public class CursorTracker {
    private static final long TICK_MS = 250;
    private static final long IDLE_MS = 15_000;

    private static final class Entry {
        final int id;
        final String name;
        volatile int x;
        volatile int y;
        volatile String tag;
        volatile Integer tagColor;
        volatile long updated;
        volatile boolean dirty;

        Entry(int id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    private final UndertowServer server;
    private final Map<Integer, Entry> cursors = new ConcurrentHashMap<>();
    private final Map<Integer, Boolean> gone = new ConcurrentHashMap<>();

    public CursorTracker(UndertowServer server) {
        this.server = server;
        new Timer("cursors", true).scheduleAtFixedRate(new TimerTask() {
            @Override
            public void run() {
                try {
                    tick();
                } catch (RuntimeException e) {
                    App.getLogger().error("Cursor batch failed", e);
                }
            }
        }, TICK_MS, TICK_MS);
    }

    public void update(User user, Integer x, Integer y) {
        if (user == null || x == null || y == null) return;
        if (!canShow(user) || x < 0 || y < 0) {
            remove(user);
            return;
        }
        if (x >= App.getWidth() || y >= App.getHeight()) return;
        long now = System.currentTimeMillis();
        Entry entry = cursors.computeIfAbsent(user.getId(), id -> new Entry(id, user.getName()));
        Faction faction = user.getDisplayedFaction().orElse(null);
        entry.tag = faction != null ? faction.getTag() : null;
        entry.tagColor = faction != null ? faction.getColor() : null;
        entry.x = x;
        entry.y = y;
        entry.updated = now;
        entry.dirty = true;
        gone.remove(user.getId());
    }

    public void remove(User user) {
        if (user != null && cursors.remove(user.getId()) != null) {
            gone.put(user.getId(), Boolean.TRUE);
        }
    }

    /** Every visible cursor, for a client that just connected. */
    public void sendSnapshot(WebSocketChannel channel) {
        List<ServerCursors.Cursor> all = new ArrayList<>();
        for (Entry e : cursors.values()) {
            all.add(new ServerCursors.Cursor(e.id, e.name, e.x, e.y, e.tag, e.tagColor));
        }
        if (!all.isEmpty()) server.send(channel, new ServerCursors(all, List.of()));
    }

    private static boolean canShow(User user) {
        return user.hasPermission("board.place") && !user.isBanned() && !user.isShadowBanned();
    }

    private void tick() {
        long now = System.currentTimeMillis();
        List<ServerCursors.Cursor> changed = new ArrayList<>();
        for (Entry e : cursors.values()) {
            if (now - e.updated > IDLE_MS) {
                if (cursors.remove(e.id, e)) gone.put(e.id, Boolean.TRUE);
                continue;
            }
            if (e.dirty) {
                e.dirty = false;
                changed.add(new ServerCursors.Cursor(e.id, e.name, e.x, e.y, e.tag, e.tagColor));
            }
        }
        List<Integer> left = new ArrayList<>(gone.keySet());
        left.forEach(gone::remove);
        if (!changed.isEmpty() || !left.isEmpty()) {
            server.broadcast(new ServerCursors(changed, left));
        }
    }
}
