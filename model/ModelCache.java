package xr.model;

import xr.harness.Harness;
import xr.json.Json;

import static xr.Xr.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/// `omp models` (about 2.4 s) and `agy models` (about 6.1 s) are slow and change rarely, so xr keeps their lists for [#TTL] in `${XDG_CACHE_HOME:-~/.cache}/xr/models-<harness>.json`. A model missing from a cached list reloads it once (see [Harness#resolve]); `--refresh` reloads it now.
public final class ModelCache {
    static final Duration TTL = Duration.ofDays(7);

    /// harnesses whose list this process loaded live, so a miss on them is final
    private static final Set<String> LIVE = new HashSet<>();

    public interface Loader {
        List<Model> load() throws IOException, InterruptedException;
    }

    public static List<Model> models(String harness, Loader live) throws IOException, InterruptedException {
        var file = file(harness);
        if (!LIVE.contains(harness) && Files.isRegularFile(file)
                && Files.getLastModifiedTime(file).toInstant().isAfter(Instant.now().minus(TTL))) {
            var cached = read(file);
            if (cached.isPresent()) return cached.get();
        }
        var models = live.load();
        LIVE.add(harness);
        if (!models.isEmpty()) write(file, models);
        return models;
    }

    /// Drops the cached list. True when the next [#models] call will load live where it read the cache before.
    public static boolean expire(String harness) throws IOException {
        return Files.deleteIfExists(file(harness)) && !LIVE.contains(harness);
    }

    private static Path file(String harness) {
        var xdg = System.getenv("XDG_CACHE_HOME");
        var home = xdg == null || xdg.isEmpty() ? HOME.resolve(".cache") : Path.of(xdg);
        return home.resolve("xr/models-" + harness + ".json");
    }

    /// An unreadable or hand-edited file counts as missing.
    private static Optional<List<Model>> read(Path file) throws IOException {
        if (!(Json.tryParse(Files.readString(file)).orElse(null) instanceof Json.Arr(List<Json> items))) return Optional.empty();
        var models = new ArrayList<Model>();
        for (var item : items) {
            if (!(item instanceof Json.Obj m) || m.str("id") == null || !(m.get("thinking") instanceof Json.Arr(List<Json> levels))) {
                return Optional.empty();
            }
            var thinking = new ArrayList<Effort>();
            for (var level : levels) {
                if (level instanceof Json.Str(var key)) Effort.of(key).ifPresent(thinking::add);
            }
            models.add(new Model(m.str("id"), List.copyOf(thinking)));
        }
        return Optional.of(List.copyOf(models));
    }

    /// Written to a temp file and moved, so a concurrent xr call reads the old list or the new one.
    private static void write(Path file, List<Model> models) throws IOException {
        Files.createDirectories(file.getParent());
        var tmp = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
        Files.writeString(tmp, Json.write(models.stream()
                .map(m -> Map.of("id", m.id(), "thinking", m.thinking().stream().map(Effort::key).toList())).toList()) + "\n");
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
