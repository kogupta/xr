package xr;

import java.util.List;

/// `findings` is never empty.
record Revise(String summary, List<Finding> findings) implements PlanVerdict {}
