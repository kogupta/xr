package xr;

import java.util.List;

/// `findings` is never empty.
record Blocked(String summary, List<Finding> findings) implements PlanVerdict {}
