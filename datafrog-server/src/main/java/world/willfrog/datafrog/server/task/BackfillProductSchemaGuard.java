package world.willfrog.datafrog.server.task;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 启动时检查补数日表、补数计划表和生成产物表存在。缺失即启动失败。
 * 这三份 SQL 由数据库属主在启动前手工执行，进程不会自动执行。
 */
@Component
public class BackfillProductSchemaGuard implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BackfillProductSchemaGuard.class);

    private static final String[] TABLES = {
            "datafrog_backfill_day",
            "datafrog_backfill_plan",
            "datafrog_generation_product"
    };

    private final JdbcTemplate jdbcTemplate;

    public BackfillProductSchemaGuard(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> missing = new ArrayList<>();
        for (String table : TABLES) {
            try {
                jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
            } catch (Exception e) {
                missing.add(table);
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException(
                    "tables missing or unreadable: " + String.join(", ", missing)
                            + "; execute datafrog-backfill-day-v1.sql, datafrog-backfill-plan-v1.sql"
                            + " and datafrog-generation-product-v1.sql before deployment");
        }
        log.info("schema guard passed: datafrog_backfill_day, datafrog_backfill_plan, datafrog_generation_product present");
    }
}
