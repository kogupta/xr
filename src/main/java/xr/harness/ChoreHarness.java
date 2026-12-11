package xr.harness;

/// A harness that ran chores in an older xr (agy, or the test harness [Fake]); kept so logs with chore sessions still read. xr no longer runs chores.
public sealed interface ChoreHarness extends Harness permits Agy, Fake {}
