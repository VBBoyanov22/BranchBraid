package dev.branchbraid.platform;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.plugins.jpeg.JPEGImageWriteParam;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

record AvatarImage(String version, byte[] bytes) {
    private static final int SIZE = 256;
    private static final int MAX_DIMENSION = 8192;
    private static final long MAX_PIXELS = 24_000_000;
    private static final int MAX_BYTES = 64 * 1024;

    static AvatarImage process(InputStream source) throws IOException {
        BufferedImage image = readSquare(source);
        byte[] bytes = jpeg(image, 0.83f);
        if (bytes.length > MAX_BYTES) {
            bytes = jpeg(image, 0.68f);
        }
        if (bytes.length > MAX_BYTES) {
            throw new IOException("Avatar cannot be compressed within the storage limit");
        }
        try {
            String version = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            return new AvatarImage(version, bytes);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static BufferedImage readSquare(InputStream source) throws IOException {
        try (var input = new MemoryCacheImageInputStream(source)) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new IOException("Unrecognized image");
            }
            var reader = readers.next();
            try {
                String format = reader.getFormatName();
                if (!format.equalsIgnoreCase("jpeg") && !format.equalsIgnoreCase("png")) {
                    throw new IOException("Unsupported image format");
                }
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION
                        || (long) width * height > MAX_PIXELS) {
                    throw new IOException("Image dimensions exceed the supported limit");
                }

                int side = Math.min(width, height);
                var parameters = reader.getDefaultReadParam();
                parameters.setSourceRegion(new Rectangle((width - side) / 2, (height - side) / 2, side, side));
                int step = Math.max(1, side / (SIZE * 2));
                parameters.setSourceSubsampling(step, step, 0, 0);
                BufferedImage decoded = reader.read(0, parameters);

                int outputSize = Math.min(SIZE, side);
                var avatar = new BufferedImage(outputSize, outputSize, BufferedImage.TYPE_INT_RGB);
                Graphics2D graphics = avatar.createGraphics();
                try {
                    graphics.setColor(Color.WHITE);
                    graphics.fillRect(0, 0, outputSize, outputSize);
                    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                    graphics.drawImage(decoded, 0, 0, outputSize, outputSize, null);
                } finally {
                    graphics.dispose();
                }
                return avatar;
            } finally {
                reader.dispose();
            }
        }
    }

    private static byte[] jpeg(BufferedImage image, float quality) throws IOException {
        var bytes = new ByteArrayOutputStream();
        var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try (var output = new MemoryCacheImageOutputStream(bytes)) {
            var options = (JPEGImageWriteParam) writer.getDefaultWriteParam();
            options.setOptimizeHuffmanTables(true);
            options.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            options.setCompressionQuality(quality);
            writer.setOutput(output);
            writer.write(null, new IIOImage(image, null, null), options);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }
}
