package dev.cadindie.sources.modrinth;

import com.squareup.moshi.JsonAdapter;
import com.squareup.moshi.Types;
import dev.cadindie.Loader;
import dev.cadindie.ResourceResult;
import dev.cadindie.ResourceVersion;
import dev.cadindie.SMML;
import dev.cadindie.modpack.Modpack;
import dev.cadindie.sources.SearchRequest;
import dev.cadindie.sources.SourceInterface;
import dev.cadindie.utils.DownloadUtils;
import dev.cadindie.utils.JSONUtils;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

public class Modrinth implements SourceInterface {
    @Override
    public String apiVersion() {
        return "v2.7.0/366f528";
    }

    @Override
    public CompletableFuture<ResourceResult[]> search(SearchRequest searchRequest) {
        HttpUrl url = new HttpUrl.Builder()
                .scheme("https")
                .host("api.modrinth.com")
                .addPathSegment("v2")
                .addPathSegment("search")
                .addQueryParameter("query", searchRequest.query)
                //.addQueryParameter("facets", searchRequest.facets)
                .addQueryParameter("index", searchRequest.sortMethod.modrinthName)
                .addQueryParameter("offset", String.valueOf(((searchRequest.page - 1) * searchRequest.limit)))
                .addQueryParameter("limit", String.valueOf(searchRequest.limit))
                .build();

        try {
            ModrinthSearchResponse searchResponse = JSONUtils.fromJson(get(url), ModrinthSearchResponse.class);
            return CompletableFuture.completedFuture(searchResponse.getHits());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public CompletableFuture<ResourceVersion[]> getProjectVersions(String projectSlug) {
        try {
            return CompletableFuture.completedFuture(fetchProjectVersions(projectSlug));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static ModrinthResourceVersion[] fetchProjectVersions(String projectSlug) throws IOException {
        return JSONUtils.fromJson(get(api("project", projectSlug, "version")), ModrinthResourceVersion[].class);
    }

    public Modpack getModpack(HttpUrl page, Loader loader) throws IOException {
        List<String> path = page.pathSegments();
        if (path.size() < 2 || path.get(1).isEmpty()) throw new IOException(page + " is not the page of a modpack");
        Map<?, ?> project = getProjects(List.of(path.get(1))).values().stream().findFirst()
                .orElseThrow(() -> new IOException("Modrinth does not know " + path.get(1)));
        if (!"modpack".equals(project.get("project_type")))
            throw new IOException(project.get("title") + " is not a modpack");

        String wanted = path.size() > 3 && path.get(2).equals("version") ? path.get(3) : null;
        ModrinthResourceVersion selected = null;
        for (ModrinthResourceVersion version : fetchProjectVersions(path.get(1))) {
            boolean loads = loader == null || List.of(version.loaders()).contains(loader);
            boolean matches = wanted == null || wanted.equals(version.id()) || wanted.equals(version.version());
            if (!loads || !matches) continue;
            if (selected == null || version.isRelease()) selected = version;
            if (version.isRelease()) break;
        }
        if (selected == null)
            throw new IOException(project.get("title") + " has no matching version" + (loader == null ? "" : " for " + loader));

        ModrinthResourceFile file = selected.primaryFile();
        if (file == null) throw new IOException(project.get("title") + " has no file to download");
        return download(file.downloadUrl(), file.sha512());
    }

    public static Modpack download(String url, String sha512) throws IOException {
        Path archive = Files.createTempFile("modpack", ".mrpack");
        try {
            DownloadUtils.download(url, archive, sha512, bytes -> { });
            return Modpack.open(archive, true);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(archive);
            throw e;
        }
    }

    public Map<String, ModrinthResourceVersion> getVersionsByHash(Collection<String> sha512) throws IOException {
        if (sha512.isEmpty()) return Map.of();
        String body = JSONUtils.moshi.adapter(Map.class).toJson(Map.of("hashes", List.copyOf(sha512), "algorithm", "sha512"));
        Request request = new Request.Builder().url(api("version_files"))
                .post(RequestBody.create(body, MediaType.get("application/json"))).build();
        JsonAdapter<Map<String, ModrinthResourceVersion>> adapter = JSONUtils.moshi.adapter(
                Types.newParameterizedType(Map.class, String.class, ModrinthResourceVersion.class));
        return adapter.fromJson(execute(request));
    }

    public Map<String, Map<?, ?>> getProjects(List<String> ids) throws IOException {
        Map<String, Map<?, ?>> projects = new HashMap<>();
        for (int start = 0; start < ids.size(); start += 100) {
            List<String> part = new ArrayList<>(ids.subList(start, Math.min(start + 100, ids.size())));
            HttpUrl url = api("projects").newBuilder()
                    .addQueryParameter("ids", JSONUtils.moshi.adapter(List.class).toJson(part)).build();
            for (Object entry : JSONUtils.fromJson(get(url), List.class)) {
                Map<?, ?> project = (Map<?, ?>) entry;
                projects.put((String) project.get("id"), project);
            }
        }
        return projects;
    }

    private static HttpUrl api(String... path) {
        HttpUrl.Builder url = new HttpUrl.Builder().scheme("https").host("api.modrinth.com").addPathSegment("v2");
        for (String segment : path) url.addPathSegment(segment);
        return url.build();
    }

    private static String get(HttpUrl url) throws IOException {
        return execute(new Request.Builder().url(url).build());
    }

    private static String execute(Request request) throws IOException {
        try (Response response = SMML.httpClient.newCall(request).execute()) {
            if (response.code() == 404) throw new IOException("Modrinth does not know " + request.url().encodedPath());
            if (!response.isSuccessful()) throw new IOException("Modrinth answered HTTP " + response.code());
            return response.body().string();
        }
    }
}
