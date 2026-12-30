import dev.cadindie.Loader;
import dev.cadindie.SMML;
import dev.cadindie.modpack.Modpack;
import dev.cadindie.modpack.ModpackFile;
import dev.cadindie.modpack.ModpackMod;
import dev.cadindie.sources.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

public class ModpackTests {
    private static final String GAME = "\"game\":\"minecraft\",\"name\":\"Test\",\"versionId\":\"1\",\"dependencies\":{\"minecraft\":\"26.4\",\"fabric-loader\":\"0.19.5\"}";

    @TempDir
    Path dir;

    private Path pack(String index, Map<String, String> entries) throws IOException {
        Path file = Files.createTempFile(dir, "pack", ".mrpack");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
            zip.putNextEntry(new ZipEntry("modrinth.index.json"));
            zip.write(index.getBytes());
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes());
            }
        }
        return file;
    }

    private static String file(String path, String url, String env) {
        return "{\"path\":\"" + path + "\",\"hashes\":{\"sha512\":\"00\"},\"downloads\":[\"" + url + "\"],\"fileSize\":1" + env + "}";
    }

    @Test
    public void installsOverridesWithClientOnesLast() throws IOException {
        Path game = dir.resolve("game");
        Modpack modpack = Modpack.open(pack("{" + GAME + ",\"files\":[" + file("mods/a.jar", "https://x/a.jar", ",\"env\":{\"client\":\"unsupported\"}") + "]}",
                Map.of("overrides/config/a.txt", "common", "client-overrides/config/a.txt", "client", "server-overrides/b.txt", "no")));
        assertEquals("26.4", modpack.mcVersion());
        assertEquals(Loader.FABRIC, modpack.loader());
        assertTrue(modpack.files().isEmpty());
        assertTrue(modpack.install(game, (name, done, total) -> { }).isEmpty());
        assertEquals("client", Files.readString(game.resolve("config/a.txt")));
        try (var left = Files.list(game)) {
            assertEquals(List.of(game.resolve("config")), left.toList());
        }
    }

    @Test
    public void keepsOptionalFilesDisabled() throws IOException {
        Modpack modpack = Modpack.open(pack("{" + GAME + ",\"files\":["
                + file("mods/on.jar", "https://x/on.jar", ",\"env\":{\"client\":\"required\",\"server\":\"optional\"}") + ","
                + file("mods/off.jar", "https://x/off.jar", ",\"env\":{\"client\":\"optional\",\"server\":\"optional\"}") + ","
                + file("mods/named.jar.disabled", "https://x/named.jar", ",\"env\":{\"client\":\"optional\"}") + ","
                + file("mods/plain.jar", "https://x/plain.jar", "") + "]}", Map.of()));
        assertEquals(List.of("mods/on.jar", "mods/off.jar.disabled", "mods/named.jar.disabled", "mods/plain.jar"),
                modpack.files().stream().map(ModpackFile::path).toList());
    }

    @Test
    public void rejectsPathsOutsideOfTheGameDirectory() throws IOException {
        for (String path : List.of("../evil", "/evil", "C:/evil", "mods/../../evil", "mods//evil"))
            assertThrows(IOException.class, () -> Modpack.open(pack("{" + GAME + ",\"files\":[" + file(path, "https://x/a", "") + "]}", Map.of())), path);
        Path game = dir.resolve("game");
        Modpack modpack = Modpack.open(pack("{" + GAME + ",\"files\":[]}", Map.of("overrides/ok.txt", "", "overrides/../../evil", "")));
        assertThrows(IOException.class, () -> modpack.install(game, (name, done, total) -> { }));
        assertFalse(Files.exists(dir.resolve("evil")));
        try (var left = Files.list(game)) {
            assertEquals(0, left.count());
        }
    }

    @Test
    public void rejectsInsecureDownloadsAndOtherLinks() throws IOException {
        assertThrows(IOException.class, () -> Modpack.open(pack("{" + GAME + ",\"files\":[" + file("mods/a.jar", "http://x/a", "") + "]}", Map.of())));
        for (String location : List.of("http://x/a.mrpack", "/missing.mrpack", "https://modrinth.com/mod/sodium"))
            assertThrows(CompletionException.class, () -> SMML.getModpack(location, Loader.FABRIC).join(), location);
    }

    @Test
    public void installsAModrinthModpack() throws IOException {
        Path game = dir.resolve("game");
        try (Modpack modpack = SMML.getModpack("https://modrinth.com/modpack/spunky-boost", Loader.FABRIC).join()) {
            long[] last = new long[2];
            List<ModpackMod> mods = modpack.install(game, (name, done, total) -> {
                synchronized (last) {
                    last[0] = Math.max(last[0], done);
                    last[1] = total;
                }
            });
            assertFalse(mods.isEmpty());
            assertEquals(last[1], last[0]);
            for (ModpackMod mod : mods) {
                assertTrue(Files.isRegularFile(game.resolve("mods").resolve(mod.fileName())), mod.fileName());
                System.out.println(mod.source() + " " + mod.name() + " " + mod.version() + " " + mod.modId());
            }
            assertTrue(mods.stream().anyMatch(mod -> mod.source() == Source.MODRINTH && !mod.projectId().isEmpty()));
        }
    }
}
