package bybjerrum.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.IIOImage;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class QuestionImageUploadTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String WEBP = "UklGRiICAABXRUJQVlA4WAoAAAAgAAAAlQAAYwAASUNDUMgBAAAAAAHIAAAAAAQwAABtbnRyUkdCIFhZWiAH4AABAAEAAAAA"
            + "AABhY3NwAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAQAA9tYAAQAAAADTLQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
            + "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAlkZXNjAAAA8AAAACRyWFlaAAABFAAAABRnWFlaAAABKAAAABRiWFlaAAABPAAA"
            + "ABR3dHB0AAABUAAAABRyVFJDAAABZAAAAChnVFJDAAABZAAAAChiVFJDAAABZAAAAChjcHJ0AAABjAAAADxtbHVjAAAAAAAA"
            + "AAEAAAAMZW5VUwAAAAgAAAAcAHMAUgBHAEJYWVogAAAAAAAAb6IAADj1AAADkFhZWiAAAAAAAABimQAAt4UAABjaWFlaIAAA"
            + "AAAAACSgAAAPhAAAts9YWVogAAAAAAAA9tYAAQAAAADTLXBhcmEAAAAAAAQAAAACZmYAAPKnAAANWQAAE9AAAApbAAAAAAAA"
            + "AABtbHVjAAAAAAAAAAEAAAAMZW5VUwAAACAAAAAcAEcAbwBvAGcAbABlACAASQBuAGMALgAgADIAMAAxADZWUDhMNAAAAC+V"
            + "wBgAD3CI998g3yV6/kMLbCNJijNERv4Z4bWL90hORP9HoqplVFVVfwcAAOaxbfX8OQQ=";

    @Test
    void storesTheOriginalWebpAndCreatesJpegPreviewOnRequest() throws Exception {
        var image = JSON.createObjectNode().put("mimeType", "image/webp").put("data", WEBP);
        var thumbnails = new ArrayList<String>();
        var stored = QuestionImageUpload.read(image, thumbnails::add);
        assertEquals("image/webp", stored.getMediaType());
        assertArrayEquals(Base64.getDecoder().decode(WEBP), stored.getContent());
        assertEquals(stored.contentHash(), QuestionImageUpload.read(
                JSON.getNodeFactory().textNode("data:image/webp;base64," + WEBP)).contentHash());
        assertEquals(1, thumbnails.size());
        var thumbnail = decodeThumbnail(thumbnails.getFirst());
        assertEquals(150, thumbnail.getWidth());
        assertEquals(100, thumbnail.getHeight());
    }

    @Test
    void rejectsCorruptAnimatedAndOversizedWebp() {
        byte[] source = Base64.getDecoder().decode(WEBP);
        var animated = source.clone();
        animated[20] |= 2;
        var wide = source.clone();
        wide[25] = 8; // VP8X width is stored as width - 1, little endian.
        var manyPixels = source.clone();
        Arrays.fill(manyPixels, 24, 26, (byte) 0xff);
        manyPixels[25] = 7;
        manyPixels[27] = (byte) 0xff;
        manyPixels[28] = 7;
        var brokenPixels = source.clone();
        Arrays.fill(brokenPixels, brokenPixels.length - 47, brokenPixels.length, (byte) 0xff);
        var headerOnly = Arrays.copyOf(source, 30);
        ByteBuffer.wrap(headerOnly).order(ByteOrder.LITTLE_ENDIAN).putInt(4, headerOnly.length - 8);
        for (byte[] bytes : List.of(animated, wide, manyPixels, headerOnly, brokenPixels,
                Arrays.copyOf(source, source.length - 1), new byte[2 * 1024 * 1024 + 1])) {
            assertThrows(IllegalArgumentException.class, () -> QuestionImageUpload.optimize(bytes, "image/webp"));
        }
        assertThrows(IllegalArgumentException.class, () -> QuestionImageUpload.optimize(source, "image/jpeg"));
    }

    @Test
    void smallJpegKeepsItsBytesAndThumbnailFitsWithin160Pixels() throws Exception {
        byte[] bytes = jpeg(new BufferedImage(300, 600, BufferedImage.TYPE_INT_RGB));
        var image = JSON.createObjectNode().put("mimeType", "image/jpeg")
                .put("data", Base64.getEncoder().encodeToString(bytes));
        var thumbnails = new ArrayList<String>();
        var stored = QuestionImageUpload.read(image, thumbnails::add);
        assertArrayEquals(bytes, stored.getContent());
        var thumbnail = decodeThumbnail(thumbnails.getFirst());
        assertEquals(80, thumbnail.getWidth());
        assertEquals(160, thumbnail.getHeight());
        assertThrows(IllegalArgumentException.class, () ->
                QuestionImageUpload.optimize(Arrays.copyOf(bytes, bytes.length - 2), "image/jpeg"));
    }

    private static BufferedImage decodeThumbnail(String url) throws Exception {
        String prefix = "data:image/jpeg;base64,";
        assertTrue(url.startsWith(prefix));
        return ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(url.substring(prefix.length()))));
    }

    @Test
    void imageObjectsRequireMatchingMimeTypeAndPlainBase64() throws Exception {
        var buffer = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB), "png", buffer);
        String base64 = Base64.getEncoder().encodeToString(buffer.toByteArray());
        var png = JSON.createObjectNode().put("mimeType", "image/png").put("data", base64);
        assertNull(QuestionImageUpload.read(JSON.nullNode()));
        assertNull(QuestionImageUpload.read(JSON.createObjectNode().path("image")));
        assertEquals(QuestionImageUpload.read(png).contentHash(),
                QuestionImageUpload.read(JSON.getNodeFactory().textNode("data:image/png;base64," + base64)).contentHash());
        for (var invalid : List.of(
                JSON.createObjectNode().put("mimeType", "image/png"),
                JSON.createObjectNode().put("data", base64),
                png.deepCopy().put("data", 123),
                png.deepCopy().put("data", ""),
                png.deepCopy().put("data", "data:image/png;base64," + base64),
                png.deepCopy().put("data", "$$??"),
                png.deepCopy().put("data", "YWJjZA=="),
                png.deepCopy().put("data", base64.substring(0, 40)),
                png.deepCopy().put("mimeType", "image/jpeg"),
                png.deepCopy().put("mimeType", "image/webp"),
                png.deepCopy().put("mimeType", "image/svg+xml"))) {
            assertThrows(IllegalArgumentException.class, () -> QuestionImageUpload.read(invalid));
        }
    }

    @Test
    void scalesLargeJpegAndRespectsExifOrientation() throws Exception {
        var photo = new BufferedImage(3300, 2400, BufferedImage.TYPE_INT_RGB);
        var random = new Random(7);
        for (int y = 0; y < photo.getHeight(); y++) {
            for (int x = 0; x < photo.getWidth(); x++) photo.setRGB(x, y, random.nextInt());
        }
        byte[] source = jpeg(photo);
        assertTrue(source.length > 7_000_000 && source.length < QuestionImageUpload.MAX_BYTES);
        byte[] exif = { (byte) 0xff, (byte) 0xe1, 0, 30, 'E', 'x', 'i', 'f', 0, 0,
                'I', 'I', 42, 0, 8, 0, 0, 0, 1, 0, 0x12, 1, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0 };
        var rotated = new ByteArrayOutputStream();
        rotated.write(source, 0, 2);
        rotated.write(exif);
        rotated.write(source, 2, source.length - 2);

        var stored = QuestionImageUpload.optimize(rotated.toByteArray(), "image/jpeg");
        var image = ImageIO.read(new ByteArrayInputStream(stored.getContent()));
        assertEquals(931, image.getWidth());
        assertEquals(1280, image.getHeight());
        assertTrue(stored.getContent().length < source.length / 3);
    }

    @Test
    void retainsPngTransparencyAndDoesNotEnlargeSmallImages() throws Exception {
        var original = new BufferedImage(48, 30, BufferedImage.TYPE_INT_ARGB);
        original.setRGB(1, 1, 0x80445566);
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(original, "png", bytes);
        var saved = QuestionImageUpload.optimize(bytes.toByteArray(), "image/png");
        var image = ImageIO.read(new ByteArrayInputStream(saved.getContent()));
        assertEquals(48, image.getWidth());
        assertEquals(30, image.getHeight());
        assertEquals(128, image.getRGB(1, 1) >>> 24);
        assertEquals(0, image.getRGB(0, 0) >>> 24);
        assertThrows(IllegalArgumentException.class,
                () -> QuestionImageUpload.optimize(bytes.toByteArray(), "image/jpeg"));
        byte[] corrupted = bytes.toByteArray();
        corrupted[corrupted.length - 1] ^= 1;
        assertThrows(IllegalArgumentException.class, () -> QuestionImageUpload.optimize(corrupted, "image/png"));
        assertThrows(IllegalArgumentException.class, () ->
                QuestionImageUpload.optimize(Arrays.copyOf(corrupted, corrupted.length - 12), "image/png"));
    }

    @Test
    void rejectsInvalidFilesOverLimitAndOversizedRaster() throws Exception {
        assertThrows(IllegalArgumentException.class,
                () -> QuestionImageUpload.optimize(new byte[]{1, 2}, "image/png"));
        assertThrows(IllegalArgumentException.class,
                () -> QuestionImageUpload.optimize(new byte[QuestionImageUpload.MAX_BYTES + 1], "image/jpeg"));
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(16_001, 1, BufferedImage.TYPE_INT_RGB), "png", bytes);
        assertThrows(IllegalArgumentException.class,
                () -> QuestionImageUpload.optimize(bytes.toByteArray(), "image/png"));
    }

    private static byte[] jpeg(BufferedImage image) throws Exception {
        var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        var bytes = new ByteArrayOutputStream();
        try (var output = new MemoryCacheImageOutputStream(bytes)) {
            writer.setOutput(output);
            var parameters = writer.getDefaultWriteParam();
            parameters.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            parameters.setCompressionQuality(0.96f);
            writer.write(null, new IIOImage(image, null, null), parameters);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }
}
