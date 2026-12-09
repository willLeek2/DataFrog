package world.willfrog.datafrog.server.httpapi;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VisibilityGuardTest {

    private final VisibilityGuard guard = new VisibilityGuard();

    @Test
    void writableIsOwnerEquals() {
        assertTrue(guard.isVisible("7", "7"));
        assertFalse(guard.isVisible("7", "8"));
        assertFalse(guard.isVisible(null, "7"));
    }

    @Test
    void ownerCanReadPrivateAndPending() {
        assertTrue(guard.isReadable("7", "7", "private", "user"));
        assertTrue(guard.isReadable("7", "7", "pending_public", "user"));
        assertTrue(guard.isReadable("7", "7", "owner_visible", "user"));
    }

    @Test
    void othersReadPublicAndSystemOnly() {
        assertTrue(guard.isReadable("7", "8", "public", "user"));
        assertTrue(guard.isReadable("7", "8", "private", "system"));
        assertFalse(guard.isReadable("7", "8", "private", "user"));
        assertFalse(guard.isReadable("7", "8", "pending_public", "user"));
        assertFalse(guard.isReadable("7", "8", "owner_visible", "user"));
    }

    @Test
    void requireReadableRejectsOthersPrivate() {
        ApiException ex = assertThrows(ApiException.class,
                () -> guard.requireReadable("7", "8", "private", "user"));
        assertTrue("FORBIDDEN_VISIBILITY".equals(ex.getCode()));
    }
}
