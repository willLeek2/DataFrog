package world.willfrog.datafrog.server.objectdata.service;

import org.springframework.stereotype.Component;

import java.util.Optional;

/** DataFrog 进程内没有对话表格内容源，按序号加载一律为空。 */
@Component
public class UnresolvedConversationTableSource implements ConversationTableSource {

    @Override
    public Optional<byte[]> loadCsv(String tableId) {
        return Optional.empty();
    }
}
