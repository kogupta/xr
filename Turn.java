package xr;

/// `pidStart` is the start time of the turn's process (absent in old events), so a later process that reuses the pid does not count as this turn.
record Turn(int n, String started, String ended, Integer exit, long pid, String pidStart, String log, String thinking) {
    String state() {
        if (ended != null) return exit != null && exit == 0 ? "done" : "failed";
        var alive = ProcessHandle.of(pid).filter(ProcessHandle::isAlive)
                .filter(p -> pidStart == null || p.info().startInstant().map(t -> t.toString().equals(pidStart)).orElse(true));
        return alive.isPresent() ? "running" : "died";
    }
}
