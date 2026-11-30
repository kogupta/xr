package xr.plan;

import xr.cli.UserError;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/// Structural plan validation and unlimited-worker critical path scheduling. All costs and times are whole minutes.
public final class PlanCheck {
    private PlanCheck() {}

    public record Task(String id, long cost, List<String> after, List<String> unblocks, String work) {
        public Task {
            after = List.copyOf(after);
            unblocks = List.copyOf(unblocks);
        }
    }

    public record Plan(String goal, Map<String, String> checks, long budget, List<Task> tasks, List<String> notDoing) {
        public Plan {
            checks = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(checks));
            tasks = List.copyOf(tasks);
            notDoing = List.copyOf(notDoing);
        }
    }

    public record Timing(long start, long finish, long slack) {}

    public record Schedule(Map<String, Timing> times, List<String> criticalPath, long makespan, long total, List<List<String>> waves) {
        public Schedule {
            times = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(times));
            criticalPath = List.copyOf(criticalPath);
            waves = waves.stream().map(List::copyOf).toList();
        }
    }

    public sealed interface Result {
        record Valid(Plan plan, Schedule schedule) implements Result {}
        record Invalid(List<String> errors) implements Result {
            public Invalid { errors = List.copyOf(errors); }
        }
    }

    /// Refuse launch without changing PlanSpec's parsing contract for record and template.
    public static void requireValid(Path path) {
        try {
            if (check(Files.readString(path)) instanceof Result.Invalid(var errors)) {
                throw new UserError(String.join("\n", errors));
            }
        } catch (IOException e) {
            throw new UserError("Plan " + path + ": " + e.getMessage());
        }
    }

    public static long cost(String text) {
        if (!text.matches("[0-9]+(?:\\.[0-9]+)?[mhd]")) throw new IllegalArgumentException("expected a positive decimal cost with m, h or d");
        var factor = switch (text.charAt(text.length() - 1)) {
            case 'm' -> 1;
            case 'h' -> 60;
            case 'd' -> 480;
            default -> throw new IllegalArgumentException("unknown unit");
        };
        try {
            long minutes = new BigDecimal(text.substring(0, text.length() - 1)).multiply(BigDecimal.valueOf(factor)).longValueExact();
            if (minutes <= 0) throw new IllegalArgumentException("cost must be positive");
            return minutes;
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("cost must fit whole minutes");
        }
    }

    /// Fence state: positive backtick count, negative tilde count, zero outside a fence.
    private static int fence(String line, int state) {
        var stripped = line.stripLeading();
        if (!stripped.startsWith("```") && !stripped.startsWith("~~~")) return state;
        char marker = stripped.charAt(0);
        int length = 0;
        while (length < stripped.length() && stripped.charAt(length) == marker) length++;
        int sign = marker == '`' ? 1 : -1;
        if (state == 0) return sign * length;
        if (Integer.signum(state) == sign && length >= Math.abs(state) && stripped.substring(length).isBlank()) return 0;
        return state;
    }

    private static Map<String, StringBuilder> sections(String text) {
        var sections = new LinkedHashMap<String, StringBuilder>();
        StringBuilder body = null;
        int fence = 0;
        for (var line : text.lines().toList()) {
            fence = fence(line, fence);
            if (fence == 0 && line.matches("^##\\s+.*$")) {
                var heading = line.substring(2).strip().toLowerCase(java.util.Locale.ROOT);
                body = heading.equals("schedule") ? null : new StringBuilder();
                if (body != null) sections.putIfAbsent(heading, body);
                continue;
            }
            if (body != null) body.append(line).append('\n');
        }
        return sections;
    }

    private static String section(Map<String, StringBuilder> sections, String name, List<String> errors) {
        var found = sections.get(name.toLowerCase(java.util.Locale.ROOT));
        var body = found == null ? "" : found.toString().strip();
        if (body.isEmpty()) errors.add(name + " [section]: missing or empty section");
        return body;
    }

    public static Result check(String text) {
        var errors = new ArrayList<String>();
        var sections = sections(text);
        var goal = section(sections, "Goal", errors);
        var checksText = section(sections, "Checks", errors);
        var budgetText = section(sections, "Budget", errors);
        var tasksText = section(sections, "Tasks", errors);
        var notDoingText = section(sections, "Not doing", errors);
        var checks = new LinkedHashMap<String, String>();
        for (var line : checksText.lines().filter(l -> !l.isBlank()).toList()) {
            var match = Pattern.compile("^- (C[0-9]+):\\s*(\\S.*)$").matcher(line.strip());
            if (!match.matches()) errors.add("Checks " + line.strip() + ": malformed check");
            else if (checks.putIfAbsent(match.group(1), match.group(2)) != null) errors.add("Checks " + match.group(1) + ": duplicate ID");
        }
        if (checks.isEmpty() && !checksText.isEmpty()) errors.add("Checks [section]: at least one check required");
        long budget = parseCost(budgetText, "Budget [section]", errors);
        var tasks = parseTasks(tasksText, errors);
        var notDoing = notDoingText.lines().map(String::strip).filter(l -> l.matches("[-*+]\\s+\\S.*")).toList();
        if (notDoing.isEmpty() && !notDoingText.isEmpty()) errors.add("Not doing [section]: at least one list item required");
        var covered = new LinkedHashSet<String>();
        long total = 0;
        for (var task : tasks.values()) {
            try { total = Math.addExact(total, task.cost()); }
            catch (ArithmeticException e) { errors.add("Tasks " + task.id() + ": total cost exceeds whole-minute range"); }
            for (var dependency : task.after()) {
                if (!tasks.containsKey(dependency)) errors.add("Tasks " + task.id() + ": After names unknown task " + dependency);
            }
            for (var check : task.unblocks()) {
                if (!checks.containsKey(check)) errors.add("Tasks " + task.id() + ": Unblocks names unknown check " + check);
                else covered.add(check);
            }
        }
        for (var id : checks.keySet()) if (!covered.contains(id)) errors.add("Checks " + id + ": no task unblocks this check");
        if (budget > 0 && total > budget) errors.add("Budget [section]: total task cost " + total + "m exceeds budget " + budget + "m");
        var order = new ArrayList<String>();
        var active = new ArrayList<String>();
        var visited = new LinkedHashSet<String>();
        for (var id : tasks.keySet()) visit(id, tasks, visited, active, order, errors);
        if (!errors.isEmpty()) return new Result.Invalid(errors);
        var plan = new Plan(goal, checks, budget, List.copyOf(tasks.values()), notDoing);
        return new Result.Valid(plan, schedule(tasks, order, total));
    }

    private static long parseCost(String text, String id, List<String> errors) {
        try { return cost(text); }
        catch (IllegalArgumentException e) {
            errors.add(id + ": malformed cost '" + text.replace('\n', ' ') + "': " + e.getMessage());
            return 0;
        }
    }

    private static List<String> cells(String line) {
        var s = line.strip();
        var cells = new ArrayList<String>();
        var cell = new StringBuilder();
        boolean separator = false;
        for (int i = s.startsWith("|") ? 1 : 0; i < s.length(); i++) {
            char c = s.charAt(i);
            separator = false;
            if (c == '|') {
                int backslashes = 0;
                for (int j = i - 1; j >= 0 && s.charAt(j) == '\\'; j--) backslashes++;
                if (backslashes % 2 != 0) {
                    cell.setLength(cell.length() - 1);
                    cell.append(c);
                } else {
                    cells.add(cell.toString().strip());
                    cell.setLength(0);
                    separator = true;
                }
            } else {
                cell.append(c);
            }
        }
        if (!separator) cells.add(cell.toString().strip());
        return cells;
    }

    private static LinkedHashMap<String, Task> parseTasks(String text, List<String> errors) {
        var tasks = new LinkedHashMap<String, Task>();
        var lines = text.lines().filter(l -> !l.isBlank()).toList();
        if (lines.isEmpty()) return tasks;
        var header = cells(lines.getFirst());
        var required = List.of("Task", "Cost", "After", "Unblocks", "Work");
        if (!header.containsAll(required) || required.stream().anyMatch(h -> java.util.Collections.frequency(header, h) != 1)) {
            errors.add("Tasks [header]: expected Task, Cost, After, Unblocks, Work columns");
            return tasks;
        }
        if (lines.size() < 2 || cells(lines.get(1)).size() != header.size() || cells(lines.get(1)).stream().anyMatch(c -> !c.matches(":?-{3,}:?"))) {
            errors.add("Tasks [separator]: malformed table separator");
        }
        for (int i = 2; i < lines.size(); i++) {
            var row = cells(lines.get(i));
            var id = row.isEmpty() ? "[row " + (i + 1) + "]" : row.get(Math.min(header.indexOf("Task"), row.size() - 1));
            if (row.size() != header.size()) {
                errors.add("Tasks " + id + ": malformed task row");
                continue;
            }
            id = row.get(header.indexOf("Task"));
            if (!id.matches("T[0-9]+")) errors.add("Tasks " + id + ": malformed task ID");
            long minutes = parseCost(row.get(header.indexOf("Cost")), "Tasks " + id, errors);
            var afterText = row.get(header.indexOf("After"));
            var after = afterText.equals("-") ? List.<String>of() : ids(afterText);
            if (after.stream().anyMatch(a -> !a.matches("T[0-9]+"))) errors.add("Tasks " + id + ": malformed After list");
            var unblocks = ids(row.get(header.indexOf("Unblocks")));
            if (unblocks.stream().anyMatch(c -> !c.matches("C[0-9]+"))) errors.add("Tasks " + id + ": Unblocks must be a non-empty list of check IDs");
            var work = row.get(header.indexOf("Work"));
            if (work.isBlank()) errors.add("Tasks " + id + ": Work is empty");
            if (tasks.putIfAbsent(id, new Task(id, minutes, after, unblocks, work)) != null) errors.add("Tasks " + id + ": duplicate ID");
        }
        if (tasks.isEmpty()) errors.add("Tasks [section]: at least one task required");
        return tasks;
    }

    private static List<String> ids(String text) {
        return Arrays.stream(text.split(",", -1)).map(String::strip).toList();
    }

    private static void visit(String id, Map<String, Task> tasks, java.util.Set<String> visited, List<String> active, List<String> order, List<String> errors) {
        int cycle = active.indexOf(id);
        if (cycle >= 0) {
            errors.add("Tasks " + String.join(" -> ", active.subList(cycle, active.size())) + " -> " + id + ": cycle");
            return;
        }
        if (!visited.add(id)) return;
        active.add(id);
        for (var dependency : tasks.get(id).after()) if (tasks.containsKey(dependency)) visit(dependency, tasks, visited, active, order, errors);
        active.removeLast();
        order.add(id);
    }

    private static Schedule schedule(Map<String, Task> tasks, List<String> order, long total) {
        var finish = new LinkedHashMap<String, Long>();
        var depth = new LinkedHashMap<String, Integer>();
        var predecessor = new LinkedHashMap<String, String>();
        long makespan = 0;
        String end = null;
        for (var id : order) {
            long start = 0;
            int wave = 0;
            for (var dependency : tasks.get(id).after()) {
                if (finish.get(dependency) > start) {
                    start = finish.get(dependency);
                    predecessor.put(id, dependency);
                }
                wave = Math.max(wave, depth.get(dependency) + 1);
            }
            long ef = start + tasks.get(id).cost();
            finish.put(id, ef);
            depth.put(id, wave);
            if (ef > makespan) { makespan = ef; end = id; }
        }
        var latest = new LinkedHashMap<String, Long>();
        for (var id : order) latest.put(id, makespan);
        var times = new LinkedHashMap<String, Timing>();
        for (var id : order.reversed()) {
            long latestStart = latest.get(id) - tasks.get(id).cost();
            times.put(id, new Timing(finish.get(id) - tasks.get(id).cost(), finish.get(id), latest.get(id) - finish.get(id)));
            for (var dependency : tasks.get(id).after()) latest.put(dependency, Math.min(latest.get(dependency), latestStart));
        }
        var critical = new ArrayList<String>();
        for (var id = end; id != null; id = predecessor.get(id)) critical.add(id);
        java.util.Collections.reverse(critical);
        var waves = new ArrayList<List<String>>();
        for (var task : tasks.values()) {
            int wave = depth.get(task.id());
            while (waves.size() <= wave) waves.add(new ArrayList<>());
            waves.get(wave).add(task.id());
        }
        return new Schedule(times, critical, makespan, total, waves);
    }

    public static String report(Result.Valid valid) {
        var plan = valid.plan();
        var schedule = valid.schedule();
        var out = new StringBuilder("Critical path: ").append(String.join(" -> ", schedule.criticalPath()))
                .append("\nMakespan: ").append(schedule.makespan()).append("m\nTotal cost: ").append(schedule.total())
                .append("m / ").append(plan.budget()).append("m budget\n\n```mermaid\ngraph LR\n");
        for (var task : plan.tasks()) out.append("  ").append(task.id()).append("[\"").append(task.id()).append(' ').append(task.cost()).append("m\"]\n");
        for (var task : plan.tasks()) for (var dependency : task.after()) out.append("  ").append(dependency).append(" --> ").append(task.id()).append('\n');
        out.append("  classDef critical stroke:#d33,stroke-width:3px\n  class ").append(String.join(",", schedule.criticalPath())).append(" critical\n```\n\n");
        for (int i = 0; i < schedule.waves().size(); i++) out.append("Wave ").append(i).append(": ").append(String.join(", ", schedule.waves().get(i))).append('\n');
        out.append("\n| Task | Earliest start | Earliest finish | Slack |\n| --- | --- | --- | --- |\n");
        for (var task : plan.tasks()) {
            var time = schedule.times().get(task.id());
            out.append("| ").append(task.id()).append(" | ").append(time.start()).append("m | ").append(time.finish()).append("m | ").append(time.slack()).append("m |\n");
        }
        return out.toString();
    }

    /// Locate headings in the original string, retaining line endings and all bytes outside Schedule.
    public static String writeSchedule(String text, Result.Valid valid) {
        var lines = Pattern.compile("[^\\r\\n]*(?:\\r\\n|\\r|\\n|$)").matcher(text);
        int fence = 0;
        int start = -1;
        int end = text.length();
        while (lines.find() && lines.start() < text.length()) {
            var line = lines.group().stripTrailing();
            fence = fence(line, fence);
            if (fence == 0 && line.matches("^##(?:\\s.*)?$")) {
                if (start >= 0) { end = lines.start(); break; }
                if (line.matches("(?i)^##\\s+schedule\\s*$")) start = lines.start();
            }
        }
        var newline = text.contains("\r\n") ? "\r\n" : "\n";
        var generated = ("## Schedule\n\n" + report(valid) + "\n").replace("\n", newline);
        if (start >= 0) return text.substring(0, start) + generated + text.substring(end);
        return text + (text.isEmpty() || text.endsWith("\n") || text.endsWith("\r") ? "" : newline) + newline + generated;
    }
}
