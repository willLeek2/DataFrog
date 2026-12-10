package world.willfrog.datafrog.server.task;

import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProductionResultValidatorTest {

    private static final ZoneId EAST_EIGHT = ZoneId.of("Asia/Shanghai");

    @Test
    void plausibleEastEightMillisAcceptsClosedIntervalAndRejectsOutside() {
        long startInclusive = ZonedDateTime.of(1990, 1, 1, 0, 0, 0, 0, EAST_EIGHT)
                .toInstant().toEpochMilli();
        long endInclusive = ZonedDateTime.of(2100, 1, 1, 0, 0, 0, 0, EAST_EIGHT)
                .toInstant().toEpochMilli();
        long beforeStart = ZonedDateTime.of(1989, 12, 31, 0, 0, 0, 0, EAST_EIGHT)
                .toInstant().toEpochMilli();
        long afterEnd = ZonedDateTime.of(2100, 1, 2, 0, 0, 0, 0, EAST_EIGHT)
                .toInstant().toEpochMilli();

        assertTrue(ProductionResultValidator.plausibleEastEightMillis(Long.toString(startInclusive)));
        assertTrue(ProductionResultValidator.plausibleEastEightMillis(Long.toString(endInclusive)));
        assertFalse(ProductionResultValidator.plausibleEastEightMillis(Long.toString(beforeStart)));
        assertFalse(ProductionResultValidator.plausibleEastEightMillis(Long.toString(afterEnd)));
    }
}
