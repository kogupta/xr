package xr;

record Turn(int n, String started, String ended, Integer exit, long pid, String log, String thinking) {
    String state() {
        if (ended != null) return exit != null && exit == 0 ? "done" : "failed";
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) ? "running" : "died";
    }
}
