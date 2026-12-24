package bybjerrum.service;

import bybjerrum.entity.QuestionImage;
import com.fasterxml.jackson.databind.JsonNode;

import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.IIOImage;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Base64;

public final class QuestionImageUpload {
    public static final int MAX_BYTES = 15 * 1024 * 1024;
    private static final int MAX_EDGE = 1280;
    private static final int MAX_SOURCE_EDGE = 16_000;
    private static final long MAX_SOURCE_PIXELS = 48_000_000;
    private static final String PNG = "data:image/png;base64,";
    private static final String JPEG = "data:image/jpeg;base64,";

    static QuestionImage read(JsonNode image) {
        if (image.isMissingNode() || image.isNull()) return null;
        if (!image.isTextual()) throw invalid();
        String input = image.textValue();
        String prefix = input.startsWith(PNG) ? PNG : input.startsWith(JPEG) ? JPEG : null;
        if (prefix == null) throw invalid();
        if (input.length() > prefix.length() + ((MAX_BYTES + 2) / 3) * 4) throw tooLarge();
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(input.substring(prefix.length()));
        } catch (IllegalArgumentException error) {
            throw invalid();
        }
        return optimize(bytes, prefix.equals(PNG) ? "image/png" : "image/jpeg");
    }

    public static QuestionImage optimize(byte[] bytes, String mediaType) {
        return new QuestionImage(mediaType, optimizeContent(bytes, mediaType, MAX_EDGE));
    }

    static byte[] optimizeContent(byte[] bytes, String mediaType, int maxEdge) {
        if (bytes.length > MAX_BYTES) throw tooLarge();
        boolean png = "image/png".equals(mediaType);
        if (!png && !"image/jpeg".equals(mediaType)) throw invalid();
        String format = png ? "png" : "jpeg";
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes));
             var output = new ByteArrayOutputStream()) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw invalid();
            var reader = readers.next();
            try {
                if (!format.equalsIgnoreCase(reader.getFormatName())) throw invalid();
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                int longest = Math.max(width, height);
                if (width <= 0 || height <= 0 || longest > MAX_SOURCE_EDGE || (long) width * height > MAX_SOURCE_PIXELS) {
                    throw new IllegalArgumentException("Billedet må højst have 48 megapixel og en kant på 16.000 pixels.");
                }

                // Decode at reduced resolution before allocating the final raster.
                int sample = Math.max(1, longest / maxEdge);
                var parameters = reader.getDefaultReadParam();
                parameters.setSourceSubsampling(sample, sample, 0, 0);
                var decoded = reader.read(0, parameters);
                double scale = Math.min(1, (double) maxEdge / longest);
                int targetWidth = Math.max(1, (int) Math.round(width * scale));
                int targetHeight = Math.max(1, (int) Math.round(height * scale));
                var result = resize(decoded, targetWidth, targetHeight, orientation(bytes, png), png);
                if (png) {
                    ImageIO.write(result, "png", output);
                } else {
                    writeJpeg(result, output);
                }
                return output.toByteArray();
            } finally {
                reader.dispose();
            }
        } catch (IOException error) {
            throw invalid();
        }
    }

    private static BufferedImage resize(BufferedImage source, int w, int h, int orientation, boolean png) {
        boolean rotated = orientation >= 5;
        var result = new BufferedImage(rotated ? h : w, rotated ? w : h,
                png && source.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        var graphics = result.createGraphics();
        try {
            var transform = switch (orientation) {
                case 2 -> new AffineTransform(-1, 0, 0, 1, w, 0);
                case 3 -> new AffineTransform(-1, 0, 0, -1, w, h);
                case 4 -> new AffineTransform(1, 0, 0, -1, 0, h);
                case 5 -> new AffineTransform(0, 1, 1, 0, 0, 0);
                case 6 -> new AffineTransform(0, 1, -1, 0, h, 0);
                case 7 -> new AffineTransform(0, -1, -1, 0, h, w);
                case 8 -> new AffineTransform(0, -1, 1, 0, 0, w);
                default -> new AffineTransform();
            };
            graphics.transform(transform);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            graphics.drawImage(source, 0, 0, w, h, null);
        } finally {
            graphics.dispose();
        }
        return result;
    }

    private static void writeJpeg(BufferedImage image, ByteArrayOutputStream bytes) throws IOException {
        var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try (var output = new MemoryCacheImageOutputStream(bytes)) {
            writer.setOutput(output);
            var parameters = writer.getDefaultWriteParam();
            parameters.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            parameters.setCompressionQuality(0.85f);
            writer.write(null, new IIOImage(image, null, null), parameters);
        } finally {
            writer.dispose();
        }
    }

    private static int orientation(byte[] bytes, boolean png) {
        var data = ByteBuffer.wrap(bytes);
        if (png) {
            for (int i = 8; i <= bytes.length - 12;) {
                int length = data.getInt(i);
                if (length < 0 || length > bytes.length - i - 12) break;
                if (data.getInt(i + 4) == 0x65584966) return tiffOrientation(data.slice(i + 8, length));
                i += 12 + length;
            }
        } else {
            for (int i = 2; i <= bytes.length - 4 && (bytes[i] & 0xff) == 0xff;) {
                int marker = bytes[i + 1] & 0xff;
                if (marker == 0xff) { i++; continue; }
                if (marker == 0xda || marker == 0xd9) break;
                int length = Short.toUnsignedInt(data.getShort(i + 2));
                if (length < 2 || length > bytes.length - i - 2) break;
                if (marker == 0xe1 && length >= 8 && data.getInt(i + 4) == 0x45786966
                        && data.getShort(i + 8) == 0) {
                    return tiffOrientation(data.slice(i + 10, length - 8));
                }
                i += 2 + length;
            }
        }
        return 1;
    }

    private static int tiffOrientation(ByteBuffer tiff) {
        if (tiff.limit() < 8) return 1;
        switch (tiff.getShort(0)) {
            case 0x4949 -> tiff.order(ByteOrder.LITTLE_ENDIAN);
            case 0x4d4d -> tiff.order(ByteOrder.BIG_ENDIAN);
            default -> { return 1; }
        }
        if (tiff.getShort(2) != 42) return 1;
        int offset = tiff.getInt(4);
        if (offset < 8 || offset > tiff.limit() - 2) return 1;
        int entries = Short.toUnsignedInt(tiff.getShort(offset));
        for (int i = offset + 2; entries > 0 && i <= tiff.limit() - 12; i += 12, entries--) {
            if (tiff.getShort(i) == 0x0112 && tiff.getShort(i + 2) == 3 && tiff.getInt(i + 4) == 1) {
                int value = tiff.getShort(i + 8);
                return value >= 1 && value <= 8 ? value : 1;
            }
        }
        return 1;
    }

    private static IllegalArgumentException tooLarge() {
        return new IllegalArgumentException("Billedet må højst fylde 15 MiB før optimering.");
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Vælg et gyldigt PNG- eller JPEG-billede.");
    }
}
