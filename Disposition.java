package xr;

/// One line of a `## Dispositions` section: `<id>: <accepted|rejected|superseded> - <reason>`.
record Disposition(String id, String resolution, String reason) {}
