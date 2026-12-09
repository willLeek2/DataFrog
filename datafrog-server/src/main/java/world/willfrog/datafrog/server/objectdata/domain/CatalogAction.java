package world.willfrog.datafrog.server.objectdata.domain;

/** 目录台账动作：生成、修改、删除都走目录记录；追加单列一档，便于按部署环境区分观察。 */
public enum CatalogAction {
    REGISTERED,
    APPENDED,
    MODIFIED,
    DELETED
}
