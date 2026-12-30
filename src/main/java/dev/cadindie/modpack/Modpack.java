package dev.cadindie.modpack;

import dev.cadindie.Loader;
import dev.cadindie.Resource;
import dev.cadindie.sources.Source;
import dev.cadindie.sources.modrinth.Modrinth;
import dev.cadindie.sources.modrinth.ModrinthResourceVersion;
import dev.cadindie.utils.DownloadUtils;
import dev.cadindie.utils.JSONUtils;
import dev.cadindie.utils.ModParser;
import okio.BufferedSource;
import okio.Okio;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public class Modpack implements Closeable {
    private static final String INDEX = "modrinth.index.json";
    private static final String[] OVERRIDES = {"overrides/", "client-overrides/"};
    private static final String DISABLED = ".disabled";
    private static final int PARALLEL_DOWNLOADS = 8;

    private final Path archive;
    private final boolean temporary;
    private final String name;
    private final String version;
    private final String mcVersion;
    private final Loader loader;
    private final String loaderVersion;
    private final List<ModpackFile> files;

    private Modpack(Path archive, boolean temporary, Map<?, ?> index) throws IOException {
        this.archive = archive;
        this.temporary = temporary;
        if (!"minecraft".equals(index.get("game")) || !(index.get("dependencies") instanceof Map<?, ?> dependencies)
                || !(dependencies.get("minecraft") instanceof String minecraft))
            throw new IOException("The modpack does not say which Minecraft version it is for");
        this.mcVersion = minecraft;
        this.name = text(index, "name");
        this.version = text(index, "versionId");
        Loader foundLoader = Loader.UNKNOWN;
        String foundVersion = "";
        for (Map.Entry<String, Loader> known : Map.of("fabric-loader", Loader.FABRIC, "quilt-loader", Loader.QUILT,
                "forge", Loader.FORGE, "neoforge", Loader.NEOFORGE).entrySet()) {
            if (dependencies.get(known.getKey()) instanceof String found) {
                foundLoader = known.getValue();
                foundVersion = found;
            }
        }
        this.loader = foundLoader;
        this.loaderVersion = foundVersion;

        List<ModpackFile> found = new ArrayList<>();
        if (index.get("files") instanceof List<?> entries) {
            for (Object entry : entries) {
                ModpackFile file = parseFile(entry);
                if (file != null) found.add(file);
            }
        }
        this.files = Collections.unmodifiableList(found);
    }

    public static Modpack open(Path archive) throws IOException {
        return open(archive, false);
    }

    public static Modpack open(Path archive, boolean deleteOnClose) throws IOException {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            ZipEntry entry = zip.getEntry(INDEX);
            if (entry == null) throw new IOException("This is not a Modrinth modpack (.mrpack)");
            try (BufferedSource source = Okio.buffer(Okio.source(zip.getInputStream(entry)))) {
                return new Modpack(archive, deleteOnClose, JSONUtils.fromJson(source.readUtf8(), Map.class));
            }
        }
    }

    public String name() {
        return name;
    }

    public String version() {
        return version;
    }

    public String mcVersion() {
        return mcVersion;
    }

    public Loader loader() {
        return loader;
    }

    public String loaderVersion() {
        return loaderVersion;
    }

    public List<ModpackFile> files() {
        return files;
    }

    public List<ModpackMod> install(Path gameDir, ModpackProgress progress) throws IOException {
        Files.createDirectories(gameDir);
        Path staging = Files.createTempDirectory(gameDir, ".modpack-");
        try {
            download(staging, progress);
            extractOverrides(staging);
            List<ModpackMod> mods = describeMods(staging.resolve("mods"));
            for (Path file : regularFiles(staging)) {
                Path target = gameDir.resolve(staging.relativize(file).toString());
                Files.createDirectories(target.getParent());
                Files.move(file, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return mods;
        } finally {
            deleteTree(staging);
        }
    }

    @Override
    public void close() throws IOException {
        if (temporary) Files.deleteIfExists(archive);
    }

    private void download(Path directory, ModpackProgress progress) throws IOException {
        long total = files.stream().mapToLong(ModpackFile::size).sum();
        AtomicLong downloaded = new AtomicLong();
        ExecutorService pool = Executors.newFixedThreadPool(PARALLEL_DOWNLOADS);
        try {
            List<Future<?>> pending = new ArrayList<>();
            for (ModpackFile file : files) {
                pending.add(pool.submit(() -> {
                    Path target = resolve(directory, file.path());
                    Files.createDirectories(target.getParent());
                    IOException failure = null;
                    for (String url : file.downloads()) {
                        AtomicLong received = new AtomicLong();
                        try {
                            DownloadUtils.download(url, target, file.sha512(), bytes -> {
                                received.addAndGet(bytes);
                                progress.update(file.fileName(), downloaded.addAndGet(bytes), total);
                            });
                            return null;
                        } catch (IOException e) {
                            downloaded.addAndGet(-received.get());
                            if (failure != null) e.addSuppressed(failure);
                            failure = e;
                        }
                    }
                    throw new IOException("Could not download " + file.fileName(), failure);
                }));
            }
            for (Future<?> result : pending) result.get();
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException cause ? cause : new IOException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("The download was interrupted", e);
        } finally {
            pool.shutdownNow();
            awaitTermination(pool);
        }
    }

    private static void awaitTermination(ExecutorService pool) {
        try {
            pool.awaitTermination(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void extractOverrides(Path directory) throws IOException {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            for (String folder : OVERRIDES) {
                for (ZipEntry entry : Collections.list(zip.entries())) {
                    if (entry.isDirectory() || !entry.getName().startsWith(folder)) continue;
                    Path target = resolve(directory, entry.getName().substring(folder.length()));
                    Files.createDirectories(target.getParent());
                    try (InputStream stream = zip.getInputStream(entry)) {
                        Files.copy(stream, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
    }

    private static List<ModpackMod> describeMods(Path modsDir) throws IOException {
        Map<String, File> jars = new LinkedHashMap<>();
        File[] found = modsDir.toFile().listFiles((dir, file) -> file.endsWith(".jar"));
        if (found == null) return List.of();
        for (File jar : found) jars.put(DownloadUtils.sha512(jar.toPath()), jar);

        Map<String, ModrinthResourceVersion> versions = Map.of();
        Map<String, Map<?, ?>> projects = Map.of();
        try {
            Modrinth modrinth = new Modrinth();
            versions = modrinth.getVersionsByHash(jars.keySet());
            projects = modrinth.getProjects(versions.values().stream().map(ModrinthResourceVersion::projectId).distinct().collect(Collectors.toList()));
        } catch (IOException e) {
            e.printStackTrace();
        }

        List<ModpackMod> mods = new ArrayList<>();
        for (Map.Entry<String, File> jar : jars.entrySet()) {
            Resource meta = parseJar(jar.getValue());
            String fileName = jar.getValue().getName();
            ModrinthResourceVersion version = versions.get(jar.getKey());
            Map<?, ?> project = version == null ? Map.of() : projects.getOrDefault(version.projectId(), Map.of());
            String jarName = meta == null || meta.name() == null ? fileName.substring(0, fileName.length() - 4) : meta.name();
            String title = text(project, "title");
            mods.add(new ModpackMod(
                    fileName,
                    meta == null || meta.id() == null ? "" : meta.id(),
                    title.isEmpty() ? jarName : title,
                    version == null ? Source.UNKNOWN : Source.MODRINTH,
                    version == null ? "" : version.projectId(),
                    version == null ? "" : version.id(),
                    version == null ? "" : version.version(),
                    text(project, "description"),
                    text(project, "icon_url")
            ));
        }
        mods.sort(Comparator.comparing(mod -> mod.name().toLowerCase()));
        return mods;
    }

    private static Resource parseJar(File jar) {
        try {
            return ModParser.parseJar(jar);
        } catch (RuntimeException e) {
            e.printStackTrace();
            return null;
        }
    }

    private static ModpackFile parseFile(Object entry) throws IOException {
        if (!(entry instanceof Map<?, ?> file) || !(file.get("hashes") instanceof Map<?, ?> hashes)
                || !(file.get("downloads") instanceof List<?> links))
            throw new IOException("The modpack has an incomplete file entry");
        String client = file.get("env") instanceof Map<?, ?> env ? text(env, "client") : "";
        if (client.equals("unsupported")) return null;
        String path = text(file, "path");
        checkPath(path);
        if (client.equals("optional") && !path.endsWith(DISABLED)) path += DISABLED;
        String sha512 = text(hashes, "sha512");
        if (sha512.isEmpty()) throw new IOException(path + " has no checksum");
        List<String> downloads = links.stream().map(String::valueOf).filter(link -> link.startsWith("https://")).collect(Collectors.toList());
        if (downloads.isEmpty()) throw new IOException(path + " has no https download");
        long size = file.get("fileSize") instanceof Number number ? number.longValue() : 0;
        return new ModpackFile(path, downloads, sha512, size);
    }

    private static void checkPath(String path) throws IOException {
        boolean unsafe = path.isEmpty() || path.startsWith("/") || path.contains("\\") || path.contains(":")
                || path.indexOf('\0') >= 0 || Stream.of(path.split("/", -1)).anyMatch(part -> part.isEmpty() || part.equals(".") || part.equals(".."));
        if (unsafe) throw new IOException("The modpack has a file outside of the game directory: " + path);
    }

    private static Path resolve(Path directory, String path) throws IOException {
        checkPath(path);
        return directory.resolve(path);
    }

    private static String text(Map<?, ?> json, String key) {
        return json.get(key) instanceof String value ? value : "";
    }

    private static List<Path> regularFiles(Path directory) throws IOException {
        try (Stream<Path> stream = Files.walk(directory)) {
            return stream.filter(Files::isRegularFile).collect(Collectors.toList());
        }
    }

    private static void deleteTree(Path directory) throws IOException {
        try (Stream<Path> stream = Files.walk(directory)) {
            for (Path path : stream.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) Files.deleteIfExists(path);
        }
    }
}
