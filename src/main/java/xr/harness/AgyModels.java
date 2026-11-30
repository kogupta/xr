package xr.harness;

import xr.cli.UserError;
import xr.model.Effort;
import xr.model.Model;
import xr.model.ModelCache;
import xr.model.ModelCatalog;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

import static xr.process.Processes.exec;

/// `agy models` prints `<id>\t<label>` lines after a "Fetching…" banner.
public final class AgyModels {
    public static List<String> load() throws IOException, InterruptedException {
        var models = ModelCache.models("agy", () -> exec(List.of("agy", "models")).lines()
                .filter(l -> l.contains("\t")).map(l -> new Model(l.substring(0, l.indexOf('\t')).strip(), List.of())).toList())
                .stream().map(Model::id).toList();
        if (models.isEmpty()) throw new UserError("`agy models` listed no models; is agy logged in?");
        return models;
    }

    static ModelCatalog catalog(List<String> ids) {
        var grouped = new LinkedHashMap<String, List<Effort>>();
        for (var id : ids) {
            var dash = id.lastIndexOf('-');
            if (dash <= 0) continue;
            Effort.of(id.substring(dash + 1)).ifPresent(level -> {
                var levels = grouped.computeIfAbsent(id.substring(0, dash), _ -> new ArrayList<>());
                if (!levels.contains(level)) levels.add(level);
            });
        }
        return new ModelCatalog(grouped.entrySet().stream().map(e -> new Model(e.getKey(), List.copyOf(e.getValue()))).toList());
    }
}
