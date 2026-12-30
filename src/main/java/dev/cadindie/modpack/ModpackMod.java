package dev.cadindie.modpack;

import dev.cadindie.sources.Source;

public record ModpackMod(
        String fileName,
        String modId,
        String name,
        Source source,
        String projectId,
        String versionId,
        String version,
        String description,
        String iconUrl
) {
}
