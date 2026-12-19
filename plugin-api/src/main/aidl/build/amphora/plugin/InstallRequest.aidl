package build.amphora.plugin;

parcelable InstallRequest {
    String sourceGameId;
    String variantId;
    /** Non-null: delta update from this buildToken; null: fresh install. */
    @nullable String installedToken;
    /** true: verify and repair existing files. */
    boolean verify = false;
    String locale;
    boolean allowMetered = false;
    /** Host-generated idempotency key persisted before startInstall (17 §8). */
    @nullable String opId;
}
