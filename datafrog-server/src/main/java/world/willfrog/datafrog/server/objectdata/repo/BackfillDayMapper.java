package world.willfrog.datafrog.server.objectdata.repo;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 补数计划按日一行。连续完整交易日重算读取覆盖区间内的 trade_date。 */
@Mapper
public interface BackfillDayMapper {

    record DayRow(String tradeDate, String status) {
    }

    @Select("SELECT to_regclass('datafrog_backfill_day') IS NOT NULL")
    boolean tableExists();

    @Select("""
            SELECT trade_date AS "tradeDate", status AS "status"
            FROM datafrog_backfill_day
            WHERE trade_date >= #{coverageStart} AND trade_date <= #{coverageEnd}
              AND (#{generationTaskId} IS NULL OR #{generationTaskId} = ''
                   OR generation_task_id = #{generationTaskId})
            ORDER BY trade_date
            """)
    List<DayRow> listInCoverage(@Param("generationTaskId") String generationTaskId,
                                @Param("coverageStart") String coverageStart,
                                @Param("coverageEnd") String coverageEnd);
}
