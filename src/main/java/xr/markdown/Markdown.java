package xr.markdown;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/// The `## Heading` sections of a brief or message. A `#` line inside a fenced block is text, not a heading.
public final class Markdown {
    /// `heading` is lowercase without its hashes; `lines` are the lines after it up to the next heading, fences included.
    public record Section(String heading, List<String> lines) {
        /// The lines between the first fence pair of this section; empty when it has none or the fence is not closed.
        public Optional<String> firstFence() {
            StringBuilder open = null;
            for (var line : lines) {
                if (line.strip().startsWith("```")) {
                    if (open != null) return Optional.of(open.toString());
                    open = new StringBuilder();
                } else if (open != null) {
                    open.append(line).append('\n');
                }
            }
            return Optional.empty();
        }
    }

    static List<Section> sections(String text) {
        var out = new ArrayList<Section>();
        String heading = null;
        var lines = new ArrayList<String>();
        var inFence = false;
        for (var line : text.lines().toList()) {
            if (line.strip().startsWith("```")) inFence = !inFence;
            if (!inFence && line.startsWith("#")) {
                if (heading != null) out.add(new Section(heading, List.copyOf(lines)));
                heading = line.replaceFirst("^#+\\s*", "").strip().toLowerCase();
                lines.clear();
            } else if (heading != null) {
                lines.add(line);
            }
        }
        if (heading != null) out.add(new Section(heading, List.copyOf(lines)));
        return out;
    }

    /// The first section with this heading.
    public static Optional<Section> section(String text, String heading) {
        return sections(text).stream().filter(s -> s.heading().equals(heading)).findFirst();
    }
}
