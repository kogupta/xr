package xr.cli;

/// The exit codes xr chooses itself. A turn that ran to its end exits with the harness's own code instead (see [xr.session.Runner#runTurn]).
public enum ExitCode {
    OK(0), FAILED(1), USAGE(2), REVISE(3), BLOCKED(4), MALFORMED(5), ROUND_LIMIT(6),
    /// a crash inside xr (an unexpected exception), so it is never read as a failed model run or a usage error
    INTERNAL_ERROR(70),
    /// a turn that xr killed at its time limit, as timeout(1) reports it
    TIMED_OUT(124);

    public final int code;

    ExitCode(int code) {
        this.code = code;
    }
}
