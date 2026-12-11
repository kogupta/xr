package xr.chore;

/// What is left of chores, which xr no longer runs: the sha-256 helper the rest of xr shares.
public final class Chore {
    private Chore() {}

    public static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
