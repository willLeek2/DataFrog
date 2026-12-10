package world.willfrog.datafrog.server.objectdata.domain;

/** 可见性档位：private、owner_visible、public、pending_public。库列写入对应小写字面。 */
public enum Visibility {
    PRIVATE("private"),
    OWNER_VISIBLE("owner_visible"),
    PUBLIC("public"),
    PENDING_PUBLIC("pending_public");

    private final String value;

    Visibility(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    public static Visibility fromValue(String v) {
        for (Visibility t : values()) {
            if (t.value.equals(v)) {
                return t;
            }
        }
        throw new IllegalArgumentException("unknown visibility: " + v);
    }
}
