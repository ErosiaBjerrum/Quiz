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
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.function.Consumer;
import java.util.zip.CRC32;

public final class QuestionImageUpload {
    public static final int MAX_BYTES = 15 * 1024 * 1024;
    private static final int MAX_WEBP_BYTES = 2 * 1024 * 1024;
    private static final int MAX_WEBP_EDGE = 2048;
    private static final long MAX_WEBP_PIXELS = 4_000_000;
    private static final int THUMBNAIL_EDGE = 160;
    private static final int MAX_EDGE = 1280;
    private static final int MAX_SOURCE_EDGE = 16_000;
    private static final long MAX_SOURCE_PIXELS = 48_000_000;
    private static final String JPEG = "data:image/jpeg;base64,";

    static QuestionImage read(JsonNode image) {
        return read(image, null);
    }

    static QuestionImage read(JsonNode image, Consumer<String> thumbnail) {
        if (image.isMissingNode() || image.isNull()) return null;
        String mediaType;
        String data;
        if (image.isObject()) {
            mediaType = image.path("mimeType").textValue();
            data = image.path("data").textValue();
            if (mediaType == null || mediaType.isBlank() || data == null || data.isBlank()) {
                throw new IllegalArgumentException("Billedet skal have både mimeType og data.");
            }
        } else {
            // Older import files and the question editor use a data URL.
            String input = image.asText("");
            int separator = input.indexOf(";base64,");
            if (!input.startsWith("data:image/") || separator < 0) throw invalid();
            mediaType = input.substring("data:".length(), separator);
            data = input.substring(separator + ";base64,".length());
        }
        int maxBytes = maxBytes(mediaType);
        if (data.length() > ((maxBytes + 2) / 3) * 4) throw tooLarge(maxBytes);
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(data);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Billedets data skal være ren Base64 uden data-URL-præfiks.");
        }
        return new QuestionImage(mediaType, optimizeContent(bytes, mediaType, MAX_EDGE, thumbnail));
    }

    public static QuestionImage optimize(byte[] bytes, String mediaType) {
        return new QuestionImage(mediaType, optimizeContent(bytes, mediaType, MAX_EDGE));
    }

    static byte[] optimizeContent(byte[] bytes, String mediaType, int maxEdge) {
        return optimizeContent(bytes, mediaType, maxEdge, null);
    }

    private static int maxBytes(String mediaType) {
        return switch (mediaType) {
            case "image/png", "image/jpeg" -> MAX_BYTES;
            case "image/webp" -> MAX_WEBP_BYTES;
            case null, default -> throw invalid();
        };
    }

    private static byte[] optimizeContent(byte[] bytes, String mediaType, int maxEdge, Consumer<String> thumbnail) {
        int maxBytes = maxBytes(mediaType);
        if (bytes.length > maxBytes) throw tooLarge(maxBytes);
        boolean png = "image/png".equals(mediaType);
        boolean webp = "image/webp".equals(mediaType);
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw invalid();
            var reader = readers.next();
            try {
                if (!mediaType.equalsIgnoreCase("image/" + reader.getFormatName())) throw invalid();
                reader.setInput(stream, true, true);
                reader.addIIOReadWarningListener((source, warning) -> { throw invalid(); });
                if (webp && reader.getNumImages(false) != 1) {
                    throw new IllegalArgumentException("Kun stillbilleder i WebP-format understøttes.");
                }
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                int longest = Math.max(width, height);
                if (webp && (longest > MAX_WEBP_EDGE || (long) width * height > MAX_WEBP_PIXELS)) {
                    throw new IllegalArgumentException("WebP-billeder må højst have 4 megapixel og en kant på 2.048 pixels.");
                }
                if (width <= 0 || height <= 0 || longest > MAX_SOURCE_EDGE || (long) width * height > MAX_SOURCE_PIXELS) {
                    throw new IllegalArgumentException("Billedet må højst have 48 megapixel og en kant på 16.000 pixels.");
                }
                if (webp) validateWebp(bytes, width, height);
                if (png) validatePng(bytes);

                // WebP is decoded in full for validation and stored without re-encoding.
                int sample = webp ? 1 : Math.max(1, longest / maxEdge);
                var parameters = reader.getDefaultReadParam();
                parameters.setSourceSubsampling(sample, sample, 0, 0);
                BufferedImage decoded;
                try {
                    decoded = reader.read(0, parameters);
                } catch (RuntimeException error) {
                    // Some ImageIO decoders raise runtime errors on corrupt pixel data.
                    throw invalid();
                }
                int orientation = webp ? 1 : orientation(bytes, png);
                if (thumbnail != null) {
                    var small = resize(decoded, width, height, THUMBNAIL_EDGE, orientation, false);
                    thumbnail.accept(JPEG + Base64.getEncoder().encodeToString(encode(small, false)));
                }
                if (webp || (!png && longest <= maxEdge && orientation == 1)) return bytes;
                return encode(resize(decoded, width, height, maxEdge, orientation, png), png);
            } finally {
                reader.dispose();
            }
        } catch (IOException error) {
            throw invalid();
        }
    }

    // ImageIO can decode a partial PNG without verifying its checksums or end marker.
    private static void validatePng(byte[] bytes) {
        ByteBuffer data = ByteBuffer.wrap(bytes);
        var crc = new CRC32();
        for (int i = 8; i <= bytes.length - 12;) {
            int length = data.getInt(i);
            if (length < 0 || length > bytes.length - i - 12) throw invalid();
            crc.reset();
            crc.update(bytes, i + 4, length + 4);
            if ((int) crc.getValue() != data.getInt(i + 8 + length)) throw invalid();
            if (data.getInt(i + 4) == 0x49454E44 && length == 0) return; // IEND
            i += 12 + length;
        }
        throw invalid();
    }

    // Check chunk boundaries and the actual frame size as well as the WebP canvas.
    private static void validateWebp(byte[] bytes, int width, int height) {
        ByteBuffer data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (bytes.length < 20 || data.getInt(4) != bytes.length - 8) throw invalid();
        int frames = 0;
        int i = 12;
        while (i <= bytes.length - 8) {
            int length = data.getInt(i + 4);
            int start = i + 8;
            if (length < 0 || length > bytes.length - start) throw invalid();
            switch (new String(bytes, i, 4, StandardCharsets.US_ASCII)) {
                case "VP8 " -> {
                    if (length < 10 || (data.getShort(start + 6) & 0x3fff) != width
                            || (data.getShort(start + 8) & 0x3fff) != height) throw invalid();
                    frames++;
                }
                case "VP8L" -> {
                    if (length < 5 || bytes[start] != 0x2f) throw invalid();
                    int dimensions = data.getInt(start + 1);
                    if (1 + (dimensions & 0x3fff) != width || 1 + ((dimensions >>> 14) & 0x3fff) != height) {
                        throw invalid();
                    }
                    frames++;
                }
                case "ANIM", "ANMF" -> throw invalid();
            }
            i = start + length + (length & 1);
        }
        if (i != bytes.length || frames != 1) throw invalid();
    }

    private static byte[] encode(BufferedImage image, boolean png) throws IOException {
        var output = new ByteArrayOutputStream();
        if (png) ImageIO.write(image, "png", output);
        else writeJpeg(image, output);
        return output.toByteArray();
    }

    private static BufferedImage resize(BufferedImage source, int width, int height, int maxEdge, int orientation, boolean png) {
        double scale = Math.min(1, (double) maxEdge / Math.max(width, height));
        int w = Math.max(1, (int) Math.round(width * scale));
        int h = Math.max(1, (int) Math.round(height * scale));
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

    private static IllegalArgumentException tooLarge(int maxBytes) {
        return new IllegalArgumentException("Billedet må højst fylde " + maxBytes / 1024 / 1024 + " MiB før optimering.");
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Vælg et gyldigt WebP-, PNG- eller JPEG-billede med korrekt MIME-type.");
    }
}
