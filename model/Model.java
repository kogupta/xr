package xr.model;


import java.util.List;

// ---------------------------------------------------------------- model catalog

public record Model(String id, List<Effort> thinking) {}
