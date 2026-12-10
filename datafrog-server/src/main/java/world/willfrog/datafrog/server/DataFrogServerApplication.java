package world.willfrog.datafrog.server;

import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableDubbo
// RetentionSweeper 每 60 秒打点，真正清扫间隔读热配置
@EnableScheduling
public class DataFrogServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(DataFrogServerApplication.class, args);
    }
}
