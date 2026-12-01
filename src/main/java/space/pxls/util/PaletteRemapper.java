package space.pxls.util;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import space.pxls.palette.Color;

/**
 * Lets the palette be re-ordered or extended without breaking the canvas.
 *
 * The board files and the pixels table store colours as palette indices, so moving a
 * colour in palette.conf would silently repaint everything placed with it. The palette
 * order the board was written with is recorded in board.palette (one RGB hex per line).
 * When palette.conf differs, every stored index is translated by matching hex values:
 * board.dat and default_board.dat here, before they are loaded, and the pixels table
 * through {@link #applyToDatabase} once the database is up. The old board files are
 * copied to backups/palette-&lt;time&gt;/ first.
 *
 * Removing a colour that is still on the board is refused: Pxls keeps the old palette
 * mapping untouched and logs an error, so restore the colour or pick a replacement.
 *
 * Without board.palette, the order in the bundled palette-previous.txt is assumed (the
 * order before the 2026 re-sort); a fresh board simply records the current palette.
 */
public final class PaletteRemapper {
    private static final Logger logger = LogManager.getLogger("PaletteRemapper");
    private static final String[] BOARD_FILES = {"default_board.dat", "board.dat"};

    private PaletteRemapper() {}

    /**
     * Translates the board files if the palette changed. Returns the old-to-new index
     * table for the database (entries equal to their index mean unchanged), or null
     * when nothing needs translating.
     */
    public static int[] remapBoardIfNeeded(Path storage, List<Color> palette) {
        Path recordFile = storage.resolve("board.palette");
        List<String> current = new ArrayList<>();
        for (Color c : palette) current.add(normalize(c.getValue()));
        try {
            List<String> previous = readRecord(recordFile, storage);
            if (previous == null || previous.equals(current)) {
                writeRecord(recordFile, current);
                return null;
            }

            Map<String, Integer> newIndex = new HashMap<>();
            for (int i = 0; i < current.size(); i++) newIndex.putIfAbsent(current.get(i), i);
            int[] map = new int[256];
            for (int i = 0; i < 256; i++) map[i] = i; // 0xFF and other markers stay as they are
            List<Integer> missing = new ArrayList<>();
            for (int i = 0; i < previous.size(); i++) {
                Integer to = newIndex.get(previous.get(i));
                if (to == null) missing.add(i);
                else map[i] = to;
            }

            if (!missing.isEmpty() && boardUses(storage, missing)) {
                List<String> names = new ArrayList<>();
                for (int i : missing) names.add(previous.get(i));
                logger.error("Palette change removes colours still on the board ({}); not remapping. Put them back in palette.conf.", names);
                return null;
            }

            Path backup = storage.resolve("backups").resolve("palette-" + System.currentTimeMillis());
            Files.createDirectories(backup);
            for (String name : BOARD_FILES) {
                Path file = storage.resolve(name);
                if (!Files.exists(file)) continue;
                Files.copy(file, backup.resolve(name), StandardCopyOption.REPLACE_EXISTING);
                byte[] data = Files.readAllBytes(file);
                for (int i = 0; i < data.length; i++) {
                    data[i] = (byte) map[data[i] & 0xFF];
                }
                Files.write(file, data);
            }
            Files.writeString(backup.resolve("board.palette"), String.join("\n", previous) + "\n");
            writeRecord(recordFile, current);
            logger.info("Palette changed ({} -> {} colours); board remapped, backup in {}", previous.size(), current.size(), backup);
            return map;
        } catch (IOException | RuntimeException e) {
            logger.error("Palette remap check failed", e);
            return null;
        }
    }

    /**
     * Translates pixels.color and users.chat_name_color with the table from {@link #remapBoardIfNeeded}, in one
     * statement so every row moves at once (no colour is translated twice).
     */
    public static void applyToDatabase(int[] map, org.jdbi.v3.core.Jdbi jdbi) {
        if (map == null) return;
        StringBuilder cases = new StringBuilder();
        for (int i = 0; i < map.length; i++) {
            if (map[i] != i) cases.append(" WHEN ").append(i).append(" THEN ").append(map[i]);
        }
        if (cases.length() == 0) return;
        String sql = "UPDATE pixels SET color = CASE color" + cases + " ELSE color END";
        int rows = jdbi.withHandle(handle -> handle.createUpdate(sql).execute());
        logger.info("Pixel history remapped to the new palette ({} rows)", rows);
        // Chat nick colours are palette indices too (negative values are gradients, untouched).
        String usersSql = "UPDATE users SET chat_name_color = CASE chat_name_color" + cases + " ELSE chat_name_color END WHERE chat_name_color >= 0";
        int users = jdbi.withHandle(handle -> handle.createUpdate(usersSql).execute());
        logger.info("Chat name colours remapped to the new palette ({} users)", users);
    }

    private static boolean boardUses(Path storage, List<Integer> indices) throws IOException {
        boolean[] wanted = new boolean[256];
        for (int i : indices) wanted[i] = true;
        for (String name : BOARD_FILES) {
            Path file = storage.resolve(name);
            if (!Files.exists(file)) continue;
            for (byte b : Files.readAllBytes(file)) {
                if (wanted[b & 0xFF]) return true;
            }
        }
        return false;
    }

    private static List<String> readRecord(Path recordFile, Path storage) throws IOException {
        if (Files.exists(recordFile)) {
            return parse(Files.readString(recordFile));
        }
        if (!Files.exists(storage.resolve("board.dat"))) {
            return null; // fresh board: nothing to translate
        }
        try (InputStream in = PaletteRemapper.class.getResourceAsStream("/palette-previous.txt")) {
            if (in == null) return null;
            return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static void writeRecord(Path recordFile, List<String> palette) throws IOException {
        Files.writeString(recordFile, String.join("\n", palette) + "\n");
    }

    private static List<String> parse(String text) {
        List<String> out = new ArrayList<>();
        for (String line : text.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            out.add(normalize(t));
        }
        return out;
    }

    private static String normalize(String hex) {
        String h = hex.trim().toUpperCase(Locale.ROOT);
        return h.startsWith("#") ? h.substring(1) : h;
    }
}
