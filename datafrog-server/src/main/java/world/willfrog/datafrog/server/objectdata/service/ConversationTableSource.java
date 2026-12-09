package world.willfrog.datafrog.server.objectdata.service;

import java.util.Optional;

/**
 * 三参数归档用的表格内容源：按表格序号取出 UTF-8 CSV 字节。
 * DataFrog 本仓库没有对话运行表格登记，默认实现解析不到任何序号。
 */
@FunctionalInterface
public interface ConversationTableSource {

    Optional<byte[]> loadCsv(String tableId);
}
