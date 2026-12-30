package dev.cadindie.modpack;

@FunctionalInterface
public interface ModpackProgress {
    void update(String fileName, long downloadedBytes, long totalBytes);
}
