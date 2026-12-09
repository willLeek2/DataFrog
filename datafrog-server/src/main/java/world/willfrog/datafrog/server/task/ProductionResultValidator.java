package world.willfrog.datafrog.server.task;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 生产结果格式与质量。毫秒列按《数据规范与约定》第 4 节东八区毫秒解释。
 * 不为毫秒时间戳列加 YYYYMMDD 伴随列（那是日期样列导出规则，不作用在毫秒列上）。
 */
@Component
public class ProductionResultValidator {

    private static final ZoneId EAST_EIGHT = ZoneId.of("Asia/Shanghai");
    private static final Pattern MS_HEADER = Pattern.compile(".*(时间戳|_ms|毫秒|timestamp).*", Pattern.CASE_INSENSITIVE);
    private static final Pattern DATE_HEADER = Pattern.compile(".*(日期|date|trade_date|交易日).*", Pattern.CASE_INSENSITIVE);

    public boolean validate(byte[] csv) {
        if (csv == null || csv.length == 0) {
            return false;
        }
        String text = new String(csv, StandardCharsets.UTF_8);
        String[] lines = text.split("\\R", -1);
        if (lines.length < 2 || lines[0].isBlank()) {
            return false;
        }
        String[] headers = lines[0].split(",", -1);
        int dataRows = 0;
        for (int i = 1; i < lines.length; i++) {
            if (lines[i].isBlank()) {
                continue;
            }
            dataRows++;
            String[] cols = lines[i].split(",", -1);
            if (cols.length != headers.length) {
                return false;
            }
            for (int c = 0; c < headers.length; c++) {
                String header = headers[c].trim();
                String value = cols[c].trim();
                if (MS_HEADER.matcher(header).matches() && !DATE_HEADER.matcher(header).matches()) {
                    if (!plausibleEastEightMillis(value)) {
                        return false;
                    }
                }
            }
        }
        return dataRows > 0;
    }

    /**
     * 东八区毫秒：Unix 纪元毫秒，墙钟按东八区解释。取值落在 1990-01-01 到 2100-01-01 的东八区范围内视为可接受。
     */
    static boolean plausibleEastEightMillis(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        long millis;
        try {
            millis = Long.parseLong(value);
        } catch (NumberFormatException e) {
            return false;
        }
        if (millis < 1_000_000_000_000L || millis > 4_102_444_800_000L) {
            return false;
        }
        ZonedDateTime zdt = Instant.ofEpochMilli(millis).atZone(EAST_EIGHT);
        LocalDate day = zdt.toLocalDate();
        return !day.isBefore(LocalDate.of(1990, 1, 1)) && !day.isAfter(LocalDate.of(2100, 1, 1));
    }
}
