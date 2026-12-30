package dev.cadindie.modpack;

import java.util.List;

public record ModpackFile(String path, List<String> downloads, String sha512, long size) {
    public String fileName() {
        return path.substring(path.lastIndexOf('/') + 1);
    }
}
