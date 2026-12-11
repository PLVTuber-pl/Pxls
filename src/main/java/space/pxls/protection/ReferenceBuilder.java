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

    /**
     * The template as players see it on the canvas. This mirrors the downscaling shader in
     * pxls-web public/include/template.js exactly: each canvas cell averages up to 16×16 samples of
     * its part of the image (fully transparent samples skipped), then nearestCustom snaps the
     * average to the palette with diffCustom and unconverted keeps only exact palette colours.
     * Sampling one pixel per cell with another colour formula disagreed with what players paint
     * on most scaled-down templates.
     */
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
        // getDisplayWidth / getDisplayHeight
        int w = (int) Math.round(t.width >= 0 ? t.width : imgW);
        int h = (int) Math.round(w * (imgH / (double) imgW));
        if (w < 1 || h < 1) throw new Invalid("Szablon ma zerowy rozmiar.");
        if (w > 2000 || h > 2000) throw new Invalid("Szablon jest za duży.");
        int[] argb = img.getRGB(0, 0, imgW, imgH, null, 0, imgW);

        List<Color> palette = App.getPalette().getColors();
        double[][] pal = new double[palette.size()][];
        double[][] palCustom = new double[palette.size()][];
        for (int i = 0; i < palette.size(); i++) {
            int v = Integer.parseInt(palette.get(i).getValue(), 16);
            pal[i] = new double[]{((v >> 16) & 0xFF) / 255.0, ((v >> 8) & 0xFF) / 255.0, (v & 0xFF) / 255.0};
            palCustom[i] = custom(pal[i]);
        }
        boolean convert = !"unconverted".equals(t.convertMode);

        // u_SampleSize, u_TexelSize; the texture is uploaded with UNPACK_FLIP_Y, so v runs bottom-up
        double ratioX = Math.max(1, imgW / (double) w), ratioY = Math.max(1, imgH / (double) h);
        double nX = Math.min(ratioX, MAX_SAMPLE), nY = Math.min(ratioY, MAX_SAMPLE);
        double texelX = 1.0 / w, texelY = 1.0 / h;
        double stepX = texelX / nX, stepY = texelY / nY;

        byte[] cells = new byte[w * h];
        for (int cy = 0; cy < h; cy++) {
            double originV = (1 - (cy + 0.5) / h) - stepY * (nY / 2 - 0.5);
            for (int cx = 0; cx < w; cx++) {
                double originU = (cx + 0.5) / w - stepX * (nX / 2 - 0.5);
                double r = 0, g = 0, b = 0;
                int count = 0;
                for (int sx = 0; sx < MAX_SAMPLE && sx < ratioX; sx++) {
                    double u = originU + stepX * sx;
                    int px = clamp((int) Math.floor(u * imgW), imgW);
                    for (int sy = 0; sy < MAX_SAMPLE && sy < ratioY; sy++) {
                        double v = originV + stepY * sy;
                        int py = imgH - 1 - clamp((int) Math.floor(v * imgH), imgH);
                        int s = argb[py * imgW + px];
                        int a = (s >>> 24) & 0xFF;
                        // pxlsfiddle keeps scale data in the top-left pixel's alpha
                        if (sx == 0 && sy == 0 && u < texelX && (1 - v) < texelY && a != 255) continue;
                        if (a == 0) continue;
                        r += ((s >> 16) & 0xFF) / 255.0;
                        g += ((s >> 8) & 0xFF) / 255.0;
                        b += (s & 0xFF) / 255.0;
                        count++;
                    }
                }
                if (count == 0) {
                    cells[cy * w + cx] = (byte) NONE;
                    continue;
                }
                double[] col = {r / count, g / count, b / count};
                int best = NONE;
                if (convert) {
                    double[] c = custom(col);
                    double bestD = Double.MAX_VALUE;
                    for (int i = 0; i < pal.length; i++) {
                        double d0 = c[0] - palCustom[i][0], d1 = c[1] - palCustom[i][1], d2 = c[2] - palCustom[i][2];
                        double d = d0 * d0 + d1 * d1 + d2 * d2;
                        if (d < bestD) {
                            bestD = d;
                            best = i;
                        }
                    }
                } else {
                    for (int i = 0; i < pal.length; i++) {
                        if (Math.abs(pal[i][0] - col[0]) < EPSILON && Math.abs(pal[i][1] - col[1]) < EPSILON && Math.abs(pal[i][2] - col[2]) < EPSILON) {
                            best = i;
                            break;
                        }
                    }
                }
                cells[cy * w + cx] = (byte) best; // an off-palette colour (unconverted) is not part of the work
            }
        }
        return trim(new Reference(t.x, t.y, w, h, cells));
    }

    private static final int MAX_SAMPLE = 16;
    private static final double EPSILON = 1.0 / 128.0;

    /** rgb2Custom: brightness, red/green-ness, blue/yellow-ness. */
    private static double[] custom(double[] rgb) {
        double lr = rgb[0] * 0.299, lg = rgb[1] * 0.587, lb = rgb[2] * 0.114;
        return new double[]{Math.sqrt(lr * lr + lg * lg + lb * lb), rgb[0] - rgb[1], rgb[2] - (rgb[0] + rgb[1]) / 2};
    }

    private static int clamp(int v, int size) {
        return v < 0 ? 0 : Math.min(size - 1, v);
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

    /**
     * The painted part of the canvas in a box: cells whose current pixel a player placed. The
     * board's background colour and the starting art (default_board.dat) are left out, so a
     * template made from a selection holds only what people painted there.
     */
    public static Reference paintedOnCanvas(int x1, int y1, int x2, int y2) {
        int x = Math.min(x1, x2), y = Math.min(y1, y2);
        int w = Math.abs(x2 - x1) + 1, h = Math.abs(y2 - y1) + 1;
        int[] authors = ProtectionStore.currentAuthors(x, y, w, h);
        byte[] cells = new byte[w * h];
        for (int cy = 0; cy < h; cy++) {
            for (int cx = 0; cx < w; cx++) {
                int c = App.getPixel(x + cx, y + cy) & 0xFF;
                boolean keep = c != NONE && authors[cy * w + cx] > 0;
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
