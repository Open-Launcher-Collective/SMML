package dev.cadindie.utils;

import dev.cadindie.SMML;
import okhttp3.Request;
import okhttp3.Response;
import okio.ByteString;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.LongConsumer;

public class DownloadUtils {
    public static void download(String url, Path target, String sha512, LongConsumer received) throws IOException {
        Request request;
        try {
            request = new Request.Builder().url(url).build();
        } catch (IllegalArgumentException e) {
            throw new IOException("Not a link: " + url, e);
        }
        try (Response response = SMML.httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException("HTTP " + response.code() + " for " + url);
            String actual;
            try (InputStream input = response.body().byteStream(); OutputStream output = Files.newOutputStream(target)) {
                actual = copy(input, output, received);
            }
            if (sha512 != null && !actual.equalsIgnoreCase(sha512)) throw new IOException("Checksum mismatch for " + url);
        }
    }

    public static String sha512(Path file) throws IOException {
        try (InputStream input = Files.newInputStream(file)) {
            return copy(input, null, bytes -> { });
        }
    }

    private static String copy(InputStream input, OutputStream output, LongConsumer received) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-512");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        byte[] buffer = new byte[65536];
        int length;
        while ((length = input.read(buffer)) > 0) {
            digest.update(buffer, 0, length);
            if (output != null) output.write(buffer, 0, length);
            received.accept(length);
        }
        return ByteString.of(digest.digest()).hex();
    }
}
