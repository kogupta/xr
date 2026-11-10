package xr.cli;

/// The exit codes of `xr wait` and of the foreground launching commands, one table for both (README, Exit codes).
public enum ExitCode {
    /// done; a plan turn with verdict AGREE
    OK(0),
    /// the worker failed, the harness exited non-zero, the launch failed, or a chore's verification failed
    FAILED(1),
    /// a usage error or a refusal before any turn starts
    USAGE(2),
    /// a plan turn with verdict REVISE
    REVISE(3),
    /// a plan turn with verdict BLOCKED (the plan needs a decision from the user)
    BLOCKED(4),
    /// a missing or malformed envelope or verdict
    MALFORMED(5),
    /// the worker asked questions; answer them with `xr reply`
    QUESTION(10),
    /// the worker cannot proceed (envelope status blocked: auth, approval, environment)
    WORKER_BLOCKED(11),
    /// the turn was lost (its supervisor died) or cancelled
    LOST(12),
    /// the turn's log has not grown for the stall window
    STALLED(13),
    /// `xr wait --timeout` elapsed before the wait was satisfied
    WAIT_TIMEOUT(14),
    /// a crash inside xr (an unexpected exception), so it is never read as a failed model run or a usage error
    INTERNAL_ERROR(70),
    /// a turn that xr killed at its time limit, as timeout(1) reports it
    TIMED_OUT(124);

    public final int code;

    ExitCode(int code) {
        this.code = code;
    }
}
