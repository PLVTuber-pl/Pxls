package space.pxls.protection;

import space.pxls.App;
import space.pxls.data.Database;
import space.pxls.palette.Color;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Set;

/**
 * PLVTuber: the reference of a protected work, one palette index per cell of its box
 * (255 = not part of the work). Built from a shared template (#tpl link: image, position and
 * width are stored server-side) or, for staff at rollout, from the current canvas.
 */
public final class ReferenceBuilder {
    public static final int NONE = 255;

    public record Reference(int x, int y, int width, int height, byte[] cells) {
        public int count() {
            int n = 0;
            for (byte b : cells) if ((b & 0xFF) != NONE) n++;
            return n;
        }
    }

    public static final class Invalid extends Exception {
        public Invalid(String message) {
            super(message);
        }
    }

    private ReferenceBuilder() {}

    /** The template as it lies on the canvas: scaled to its width, colours snapped to the palette. */
    public static Reference fromTemplate(Database.PublicTemplate t) throws Invalid {
        byte[] png = App.getDatabase().getPublicTemplateImage(t.id).orElseThrow(() -> new Invalid("Szablon nie ma obrazka."));
        BufferedImage img;
        try {
            img = ImageIO.read(new ByteArrayInputStream(png));
        } catch (Exception e) {
            throw new Invalid("Nie udało się odczytać obrazka szablonu.");
        }
        if (img == null) throw new Invalid("Nie udało się odczytać obrazka szablonu.");
        int imgW = img.getWidth(), imgH = img.getHeight();
        int w = t.width > 0 ? t.width : imgW;
        int h = Math.max(1, (int) Math.round(imgH * (w / (double) imgW)));
        if (w > 2000 || h > 2000) throw new Invalid("Szablon jest za duży.");

        List<Color> palette = App.getPalette().getColors();
        int[][] rgb = new int[palette.size()][3];
        for (int i = 0; i < palette.size(); i++) {
            int v = Integer.parseInt(palette.get(i).getValue(), 16);
            rgb[i] = new int[]{(v >> 16) & 0xFF, (v >> 8) & 0xFF, v & 0xFF};
        }
        byte[] cells = new byte[w * h];
        for (int cy = 0; cy < h; cy++) {
            int sy = Math.min(imgH - 1, (int) ((cy + 0.5) * imgH / h));
            for (int cx = 0; cx < w; cx++) {
                int sx = Math.min(imgW - 1, (int) ((cx + 0.5) * imgW / w));
                int argb = img.getRGB(sx, sy);
                int a = (argb >>> 24) & 0xFF;
                if (a < 128) {
                    cells[cy * w + cx] = (byte) NONE;
                    continue;
                }
                int r = (argb >> 16) & 0xFF, g = (argb >> 8) & 0xFF, b = argb & 0xFF;
                int best = 0;
                long bestD = Long.MAX_VALUE;
                for (int i = 0; i < rgb.length; i++) {
                    long dr = r - rgb[i][0], dg = g - rgb[i][1], db = b - rgb[i][2];
                    long d = dr * dr * 3 + dg * dg * 4 + db * db * 2;
                    if (d < bestD) {
                        bestD = d;
                        best = i;
                    }
                }
                cells[cy * w + cx] = (byte) best;
            }
        }
        return trim(new Reference(t.x, t.y, w, h, cells));
    }

    /**
     * The current canvas in a box. With members given, only cells whose current pixel was placed
     * by one of them are part of the work.
     */
    public static Reference fromCanvas(int x1, int y1, int x2, int y2, Set<Integer> members) {
        int x = Math.min(x1, x2), y = Math.min(y1, y2);
        int w = Math.abs(x2 - x1) + 1, h = Math.abs(y2 - y1) + 1;
        int[] authors = members == null ? null : ProtectionStore.currentAuthors(x, y, w, h);
        byte[] cells = new byte[w * h];
        for (int cy = 0; cy < h; cy++) {
            for (int cx = 0; cx < w; cx++) {
                int c = App.getPixel(x + cx, y + cy) & 0xFF;
                boolean keep = c != NONE && (members == null || members.contains(authors[cy * w + cx]));
                cells[cy * w + cx] = (byte) (keep ? c : NONE);
            }
        }
        return trim(new Reference(x, y, w, h, cells));
    }

    /** Drops empty rows/columns at the edges and the part that lies outside the canvas. */
    public static Reference trim(Reference r) {
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = -1, maxY = -1;
        int cw = App.getWidth(), ch = App.getHeight();
        for (int cy = 0; cy < r.height(); cy++) {
            for (int cx = 0; cx < r.width(); cx++) {
                int ax = r.x() + cx, ay = r.y() + cy;
                if (ax < 0 || ay < 0 || ax >= cw || ay >= ch) continue;
                if ((r.cells()[cy * r.width() + cx] & 0xFF) == NONE) continue;
                minX = Math.min(minX, cx);
                minY = Math.min(minY, cy);
                maxX = Math.max(maxX, cx);
                maxY = Math.max(maxY, cy);
            }
        }
        if (maxX < 0) return new Reference(r.x(), r.y(), 0, 0, new byte[0]);
        int w = maxX - minX + 1, h = maxY - minY + 1;
        byte[] cells = new byte[w * h];
        for (int cy = 0; cy < h; cy++) {
            for (int cx = 0; cx < w; cx++) {
                int ax = r.x() + minX + cx, ay = r.y() + minY + cy;
                boolean inside = ax >= 0 && ay >= 0 && ax < cw && ay < ch;
                cells[cy * w + cx] = inside ? r.cells()[(minY + cy) * r.width() + (minX + cx)] : (byte) NONE;
            }
        }
        return new Reference(r.x() + minX, r.y() + minY, w, h, cells);
    }
}
