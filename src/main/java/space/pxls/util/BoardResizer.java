package space.pxls.util;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

/**
 * Lets the canvas grow mid-event: raise board.width/height in pxls.conf and restart.
 *
 * The board files are flat width*height byte arrays (index = x + width * y), so a new
 * size means re-laying every row. The board grows to the right and down: every existing
 * pixel keeps its coordinates, so pixel history in the database, templates and shared
 * links stay valid. The old files are copied to backups/resize-&lt;time&gt;/ first.
 * Shrinking is refused (it would destroy art); Pxls then stops on the size mismatch as before.
 *
 * The current size is recorded in board.size ("width height") after every start; without
 * that file a square board's size is inferred from board.dat's length.
 */
public final class BoardResizer {
    private static final Logger logger = LogManager.getLogger("BoardResizer");

    /** File name and the byte that fills the new area. */
    private record Layer(String file, byte fill) {}

    private BoardResizer() {}

    public static void resizeIfNeeded(Path storage, int width, int height, byte defaultColor) {
        Path sizeFile = storage.resolve("board.size");
        Path boardFile = storage.resolve("board.dat");
        try {
            int[] old = readSize(sizeFile, boardFile);
            if (old != null && (old[0] != width || old[1] != height)) {
                if (width < old[0] || height < old[1]) {
                    logger.error("Refusing to shrink the board from {}x{} to {}x{}; restore board.width/height", old[0], old[1], width, height);
                    return;
                }
                Layer[] layers = {
                    new Layer("default_board.dat", defaultColor),
                    new Layer("board.dat", defaultColor),
                    new Layer("heatmap.dat", (byte) 0),
                    new Layer("placemap.dat", (byte) 0),      // 0 = placeable
                    new Layer("virginmap.dat", (byte) 0xFF),  // 0xFF = never placed on
                };
                Path backup = storage.resolve("backups").resolve("resize-" + System.currentTimeMillis());
                Files.createDirectories(backup);
                for (Layer layer : layers) {
                    Path file = storage.resolve(layer.file());
                    if (!Files.exists(file)) continue;
                    Files.copy(file, backup.resolve(layer.file()), StandardCopyOption.REPLACE_EXISTING);
                    byte[] data = Files.readAllBytes(file);
                    if (data.length != old[0] * old[1]) {
                        logger.warn("{} is {} bytes, expected {}; leaving it for the normal size check", layer.file(), data.length, old[0] * old[1]);
                        continue;
                    }
                    Files.write(file, grow(data, old[0], old[1], width, height, layer.fill()));
                }
                logger.info("Board grown from {}x{} to {}x{} (backup in {})", old[0], old[1], width, height, backup);
            }
            if (Files.exists(boardFile)) {
                Files.writeString(sizeFile, width + " " + height);
            }
        } catch (IOException | RuntimeException e) {
            logger.error("Board resize check failed", e);
        }
    }

    /** Copies each old row to the same x,y in a bigger array filled with `fill`. */
    static byte[] grow(byte[] data, int oldW, int oldH, int newW, int newH, byte fill) {
        byte[] out = new byte[newW * newH];
        Arrays.fill(out, fill);
        for (int y = 0; y < oldH; y++) {
            System.arraycopy(data, y * oldW, out, y * newW, oldW);
        }
        return out;
    }

    private static int[] readSize(Path sizeFile, Path boardFile) throws IOException {
        if (Files.exists(sizeFile)) {
            String[] parts = Files.readString(sizeFile).trim().split("\\s+");
            return new int[]{Integer.parseInt(parts[0]), Integer.parseInt(parts[1])};
        }
        if (!Files.exists(boardFile)) return null;
        long length = Files.size(boardFile);
        long side = Math.round(Math.sqrt(length));
        return side * side == length ? new int[]{(int) side, (int) side} : null;
    }
}
