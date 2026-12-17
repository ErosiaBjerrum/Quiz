package bybjerrum.service;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.IIOImage;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class QuestionImageUploadTest {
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
