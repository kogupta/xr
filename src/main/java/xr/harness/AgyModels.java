package xr.harness;

import xr.cli.UserError;
import xr.model.Model;
import xr.model.ModelCache;

import java.io.IOException;
import java.util.List;

import static xr.process.Processes.exec;

// ---------------------------------------------------------------- chores (agy)

/// `agy models` prints `<id>\t<label>` lines after a "Fetching…" banner.
public final class AgyModels {
    public static List<String> load() throws IOException, InterruptedException {
        var models = ModelCache.models("agy", () -> exec(List.of("agy", "models")).lines()
                .filter(l -> l.contains("\t")).map(l -> new Model(l.substring(0, l.indexOf('\t')).strip(), List.of())).toList())
                .stream().map(Model::id).toList();
        if (models.isEmpty()) throw new UserError("`agy models` listed no models; is agy logged in?");
        return models;
    }
}
