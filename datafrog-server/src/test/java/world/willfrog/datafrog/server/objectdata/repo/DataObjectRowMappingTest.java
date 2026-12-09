package world.willfrog.datafrog.server.objectdata.repo;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DataObjectRowMappingTest {

    @Test
    void dataObjectRowHasTwentyFiveRecordComponents() {
        assertEquals(25, DataObjectRow.class.getRecordComponents().length);
    }

    @Test
    void dataObjectVersionRowHasSeventeenRecordComponents() {
        assertEquals(17, DataObjectVersionRow.class.getRecordComponents().length);
    }
}
