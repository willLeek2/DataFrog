package world.willfrog.datafrog.server.objectdata.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class ContentStorageServiceTest {

    private static final String CONTENT_PATH = "obj-1/v1";

    @TempDir
    Path dataRoot;

    private ContentStorageService store;

    @BeforeEach
    void startStore() {
        store = new ContentStorageService(dataRoot.toString(), false);
        store.verifyDataRootVolume();
        byte[] csv = """
                symbol,name,close,trade_date
                S1,贵州茅台,1.5,2024-06-01
                S1,五粮液,2.0,2024-06-02
                S2,x,1.5,NaN
                S2,x,1.5,not-a-date
                S2,x,1.5,2024-01-01
                S3,y,9,NaN
                """.getBytes(StandardCharsets.UTF_8);
        ContentStorageService.PendingPart pending = store.writePendingPart(csv);
        store.commitPart(CONTENT_PATH, pending, 1);
    }

    @AfterEach
    void stopStore() {
        if (store != null) {
            store.closeRootConnection();
        }
    }

    @Test
    void openRootThenDuplicateAndCloseDerivedDoesNotThrow() throws Exception {
        try (Connection derived = store.openDerivedConnectionForTest()) {
            assertNotNull(derived);
            assertFalse(derived.isClosed());
        }
    }

    @Test
    void textEqualsHitsChineseName() {
        ContentStorageService.ConditionEval hit = store.evaluateCondition(
                CONTENT_PATH, "symbol", "S1", "name", "等于", "贵州茅台",
                "trade_date", null, null);
        assertEquals(1, countHits(hit));
        assertEquals("贵州茅台", hit.value());
        assertEquals("2024-06-01", hit.date());
    }

    @Test
    void numericEqualsStillHitsClose() {
        ContentStorageService.ConditionEval hit = store.evaluateCondition(
                CONTENT_PATH, "symbol", "S1", "close", "等于", "1.5",
                "trade_date", null, null);
        assertEquals(1, countHits(hit));
        assertEquals("1.5", hit.value());
        assertEquals("2024-06-01", hit.date());
    }

    @Test
    void unparseableDatesAreExcludedWithoutTimeRange() {
        ContentStorageService.ConditionEval mixed = store.evaluateCondition(
                CONTENT_PATH, "symbol", "S2", "close", "等于", "1.5",
                "trade_date", null, null);
        assertEquals(1, mixed.scopedRowCount());
        assertEquals("1.5", mixed.value());
        assertEquals("2024-01-01", mixed.date());

        ContentStorageService.ConditionEval onlyUnparseable = store.evaluateCondition(
                CONTENT_PATH, "symbol", "S3", "close", "等于", "9",
                "trade_date", null, null);
        assertEquals(0, onlyUnparseable.scopedRowCount());
        assertNull(onlyUnparseable.value());
        assertNull(onlyUnparseable.date());
    }

    private static long countHits(ContentStorageService.ConditionEval hit) {
        return hit.value() == null ? 0 : 1;
    }
}
