package world.willfrog.datafrog.server.objectdata.domain;

/** 可见性档位：当前开放私有（private）与所有者可见（owner_visible）。 */
public enum Visibility {
    PRIVATE("private"),
    OWNER_VISIBLE("owner_visible");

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
