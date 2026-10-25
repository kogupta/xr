package xr;

import static xr.Xr.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

record ModelCatalog(List<Model> models) {
    static ModelCatalog load() throws IOException, InterruptedException {
        // omp colours its table even when piped; strip ANSI SGR codes before parsing
        var out = exec(List.of("omp", "models")).replaceAll("\u001B\\[[0-9;]*m", "");
        var models = new ArrayList<Model>();
        String provider = null;
        for (var line : out.split("\n")) {
            var header = line.strip();
            if (header.matches("[\\w.-]+ \\(\\d+\\)")) {
                provider = header.substring(0, header.indexOf(' '));
            } else if (provider != null && line.startsWith("│")) {
                var cols = line.split("│");
                if (cols.length < 5) continue;
                var name = cols[1].strip();
                if (name.isEmpty() || name.equals("model")) continue;
                var levels = List.of(cols[4].strip().split(",")).stream().map(String::strip).filter(s -> !s.isEmpty()).toList();
                models.add(new Model(provider + "/" + name, levels));
            }
        }
        return new ModelCatalog(List.copyOf(models));
    }

    /// Exact provider/id, or a bare id when it is unique; anything else lists valid choices.
    Model resolve(String requested, String thinking) {
        var matches = models.stream()
                .filter(m -> m.id().equals(requested) || m.id().endsWith("/" + requested))
                .toList();
        if (matches.size() != 1) {
            throw new UserError("unknown or ambiguous model '" + requested + "'. valid:\n  "
                    + models.stream().map(Model::id).collect(Collectors.joining("\n  ")));
        }
        var model = matches.getFirst();
        if (!model.thinking().contains(thinking)) {
            throw new UserError("thinking '" + thinking + "' not supported by " + model.id() + "; valid: " + String.join(",", model.thinking()));
        }
        return model;
    }
}
