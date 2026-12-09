package world.willfrog.datafrog.server.task;

import org.junit.jupiter.api.Test;
import org.springframework.boot.ApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import world.willfrog.datafrog.server.maintenance.RetentionSchemaGuard;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectMapper;
import world.willfrog.datafrog.server.objectdata.repo.DataObjectVersionMapper;
import world.willfrog.datafrog.server.objectdata.repo.SemanticDefinitionMapper;
import world.willfrog.datafrog.server.objectdata.service.InitialDefinitionLoader;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SchemaGuardStartupTest {

    private static final ApplicationArguments ARGS = mock(ApplicationArguments.class);

    @Test
    void generationTaskGuardThrowsWhenTableMissing() {
        JdbcTemplate jdbc = jdbcThatFails();
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> new GenerationTaskSchemaGuard(jdbc).run(ARGS));
        assertTrue(ex.getMessage().contains("datafrog_generation_task"));
    }

    @Test
    void modificationTaskGuardThrowsWhenTableMissing() {
        JdbcTemplate jdbc = jdbcThatFails();
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> new ModificationTaskSchemaGuard(jdbc).run(ARGS));
        assertTrue(ex.getMessage().contains("datafrog_modification_task"));
    }

    @Test
    void retentionGuardThrowsWhenTableMissing() {
        JdbcTemplate jdbc = jdbcThatFails();
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> new RetentionSchemaGuard(jdbc).run(ARGS));
        assertTrue(ex.getMessage().contains("retention tables missing"));
    }

    @Test
    void backfillProductGuardThrowsWhenTableMissing() {
        JdbcTemplate jdbc = jdbcThatFails();
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> new BackfillProductSchemaGuard(jdbc).run(ARGS));
        assertTrue(ex.getMessage().contains("tables missing or unreadable"));
    }

    @Test
    void objectStoreGuardThrowsWhenTableMissing() {
        DataObjectMapper objectMapper = mock(DataObjectMapper.class);
        SemanticDefinitionMapper definitionMapper = mock(SemanticDefinitionMapper.class);
        DataObjectVersionMapper versionMapper = mock(DataObjectVersionMapper.class);
        when(objectMapper.tableExists()).thenReturn(false);
        when(definitionMapper.tableExists()).thenReturn(true);
        when(versionMapper.tableExists()).thenReturn(true);
        when(versionMapper.catalogTableExists()).thenReturn(true);

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> new InitialDefinitionLoader(definitionMapper, objectMapper, versionMapper).run(ARGS));
        assertTrue(ex.getMessage().contains("datafrog_data_object"));
    }

    private static JdbcTemplate jdbcThatFails() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Integer.class)))
                .thenThrow(new RuntimeException("relation does not exist"));
        return jdbc;
    }
}
