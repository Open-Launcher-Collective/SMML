package dev.cadindie.sources.modrinth;

import dev.cadindie.ResourceFile;

import java.util.Map;

public class ModrinthResourceFile implements ResourceFile {
    private final String id;
    private final String url;
    private final String filename;
    private final Boolean primary;
    private final Long size;
    private final Map<String, String> hashes;

    public ModrinthResourceFile(String id, String url, String filename, Boolean primary, Long size, Map<String, String> hashes) {
        this.id = id;
        this.url = url;
        this.filename = filename;
        this.primary = primary;
        this.size = size;
        this.hashes = hashes;
    }

    public boolean isPrimary() {
        return Boolean.TRUE.equals(primary);
    }

    public String sha512() {
        return hashes == null ? null : hashes.get("sha512");
    }

    @Override
    public String downloadUrl() {
        return url;
    }

    @Override
    public long fileSize() {
        return size;
    }

    @Override
    public String fileName() {
        return filename;
    }
}
