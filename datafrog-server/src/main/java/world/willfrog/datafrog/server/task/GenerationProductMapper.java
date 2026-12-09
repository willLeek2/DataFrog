package world.willfrog.datafrog.server.task;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface GenerationProductMapper {

    @Insert("INSERT INTO datafrog_generation_product (task_id, shard_id, path, validated) "
            + "VALUES (#{taskId}, #{shardId}, #{path}, #{validated}) "
            + "ON CONFLICT (task_id, shard_id) DO UPDATE SET path = EXCLUDED.path, validated = EXCLUDED.validated")
    int upsert(GenerationProductEntity row);

    @Select("SELECT * FROM datafrog_generation_product WHERE task_id = #{taskId} AND validated = TRUE "
            + "ORDER BY shard_id")
    List<GenerationProductEntity> listValidated(@Param("taskId") String taskId);

    @Select("SELECT * FROM datafrog_generation_product WHERE task_id = #{taskId} AND shard_id = #{shardId}")
    GenerationProductEntity find(@Param("taskId") String taskId, @Param("shardId") String shardId);

    @Update("UPDATE datafrog_generation_product SET validated = #{validated} "
            + "WHERE task_id = #{taskId} AND shard_id = #{shardId}")
    int markValidated(@Param("taskId") String taskId, @Param("shardId") String shardId,
                      @Param("validated") boolean validated);
}
