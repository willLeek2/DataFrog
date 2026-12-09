package world.willfrog.datafrog.server.task;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 生成任务分片字节与路径表。批准前不调用数据对象登记或追加。
 * 进入结算之前，收运行结果的路径必须先 put；否则 listValidated 为空，部分成功会全部写成失败。
 */
@Component
public class GenerationProductStore {

    private final Path root;
    private final GenerationProductMapper mapper;

    public GenerationProductStore(
            @Value("${datafrog.generation.product-root:data/generation-products}") String root,
            GenerationProductMapper mapper) {
        this.root = Path.of(root);
        this.mapper = mapper;
    }

    public void put(String taskId, String shardId, byte[] bytes, boolean validated) {
        Path file = root.resolve(taskId).resolve(shardId);
        try {
            Files.createDirectories(file.getParent());
            Files.write(file, bytes == null ? new byte[0] : bytes);
        } catch (IOException e) {
            throw new IllegalStateException("write generation product failed: " + file, e);
        }
        GenerationProductEntity row = new GenerationProductEntity();
        row.setTaskId(taskId);
        row.setShardId(shardId);
        row.setPath(taskId + "/" + shardId);
        row.setValidated(validated);
        mapper.upsert(row);
    }

    public List<GenerationProductEntity> listValidated(String taskId) {
        List<GenerationProductEntity> rows = mapper.listValidated(taskId);
        return rows == null ? List.of() : rows;
    }

    public byte[] read(String taskId, String shardId) {
        GenerationProductEntity row = mapper.find(taskId, shardId);
        if (row == null) {
            return new byte[0];
        }
        Path file = root.resolve(row.getPath());
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new IllegalStateException("read generation product failed: " + file, e);
        }
    }

    public byte[] concatValidatedCsv(String taskId) {
        List<byte[]> parts = new ArrayList<>();
        String header = null;
        StringBuilder body = new StringBuilder();
        for (GenerationProductEntity row : listValidated(taskId)) {
            String text = new String(read(taskId, row.getShardId()));
            String[] lines = text.split("\\R", -1);
            if (lines.length == 0) {
                continue;
            }
            if (header == null) {
                header = lines[0];
            }
            for (int i = 1; i < lines.length; i++) {
                if (!lines[i].isBlank()) {
                    body.append(lines[i]).append('\n');
                }
            }
        }
        if (header == null) {
            return new byte[0];
        }
        return (header + "\n" + body).getBytes();
    }
}
