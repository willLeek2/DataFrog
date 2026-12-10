package world.willfrog.datafrog.server.objectdata;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertFalse;

class PresetSemanticDefinitionYamlTest {

    @Test
    void genericTableYamlHasRequiredFields() {
        Map<String, Object> spec = load("semantic-definitions/initial/generic_table.yaml");
        assertEquals("通用表格", spec.get("displayName"));
        assertNotNull(spec.get("methodId"));
        assertFalse(String.valueOf(spec.get("methodId")).isBlank());
        assertFalse(String.valueOf(spec.get("definition")).isBlank());
    }

    @Test
    void basicStockDailyYamlHasRequiredFields() {
        Map<String, Object> spec = load("semantic-definitions/initial/basic_stock_daily.yaml");
        assertEquals("基础股票日线", spec.get("displayName"));
        assertNotNull(spec.get("methodId"));
        assertFalse(String.valueOf(spec.get("methodId")).isBlank());
        assertFalse(String.valueOf(spec.get("definition")).isBlank());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> load(String path) {
        InputStream in = PresetSemanticDefinitionYamlTest.class.getClassLoader().getResourceAsStream(path);
        assertNotNull(in, path);
        return new Yaml().load(in);
    }
}
