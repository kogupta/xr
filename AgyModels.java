package xr;

import static xr.Xr.*;

import java.io.IOException;
import java.util.List;

// ---------------------------------------------------------------- chores (agy)

/// `agy models` prints `<id>\t<label>` lines after a "Fetching…" banner.
final class AgyModels {
    static List<String> load() throws IOException, InterruptedException {
        var models = exec(List.of("agy", "models")).lines()
                .filter(l -> l.contains("\t")).map(l -> l.substring(0, l.indexOf('\t')).strip()).toList();
        if (models.isEmpty()) throw new UserError("`agy models` listed no models; is agy logged in?");
        return models;
    }
}
