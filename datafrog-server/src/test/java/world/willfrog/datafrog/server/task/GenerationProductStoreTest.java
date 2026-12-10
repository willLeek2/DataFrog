package world.willfrog.datafrog.server.task;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GenerationProductStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void putWritesBytesUnderTaskAndShardPath() throws Exception {
        GenerationProductMapper mapper = mock(GenerationProductMapper.class);
        GenerationProductStore store = new GenerationProductStore(tempDir.toString(), mapper);
        byte[] csv = "trade_date,value\n2020-01-01,1\n".getBytes(StandardCharsets.UTF_8);

        store.put("task-a", "1", csv, true);

        Path file = tempDir.resolve("task-a").resolve("1");
        assertTrue(Files.isRegularFile(file));
        assertArrayEquals(csv, Files.readAllBytes(file));
    }

    @Test
    void concatValidatedCsvKeepsHeaderOnce() {
        GenerationProductMapper mapper = mock(GenerationProductMapper.class);
        GenerationProductStore store = new GenerationProductStore(tempDir.toString(), mapper);
        store.put("task-b", "1", "h,v\n1,a\n".getBytes(StandardCharsets.UTF_8), true);
        store.put("task-b", "2", "h,v\n2,b\n".getBytes(StandardCharsets.UTF_8), true);
        GenerationProductEntity first = new GenerationProductEntity();
        first.setTaskId("task-b");
        first.setShardId("1");
        first.setPath("task-b/1");
        first.setValidated(true);
        GenerationProductEntity second = new GenerationProductEntity();
        second.setTaskId("task-b");
        second.setShardId("2");
        second.setPath("task-b/2");
        second.setValidated(true);
        when(mapper.listValidated("task-b")).thenReturn(List.of(first, second));
        when(mapper.find(any(), any())).thenAnswer(invocation -> {
            String shard = invocation.getArgument(1);
            return "1".equals(shard) ? first : second;
        });

        String text = new String(store.concatValidatedCsv("task-b"), StandardCharsets.UTF_8);

        assertEquals("h,v\n1,a\n2,b\n", text);
    }
}
