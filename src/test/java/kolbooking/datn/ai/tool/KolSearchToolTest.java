package kolbooking.datn.ai.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import kolbooking.datn.common.exception.BusinessException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class KolSearchToolTest {
    private final ObjectMapper json = new ObjectMapper();
    private final KolSearchTool tool = new KolSearchTool();

    @Test
    void defaultsAndCapsTheResultLimit() {
        assertThat(tool.parse(null).limit()).isEqualTo(10);
        assertThat(tool.parse(arguments("{}")).limit()).isEqualTo(10);
        assertThat(tool.parse(arguments("{\"limit\":5}")).limit()).isEqualTo(5);
        assertThat(tool.parse(arguments("{\"limit\":50}")).limit()).isEqualTo(20);
        assertThat(tool.parse(arguments("{\"limit\":0}")).limit()).isEqualTo(10);
    }

    @Test
    void rejectsAnythingOutsideTheArgumentAllowlist() {
        assertThatThrownBy(() -> tool.parse(arguments("{\"categorySlug\":\"beauty\"}")))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("AI_SERVICE_BAD_RESPONSE"));
        assertThatThrownBy(() -> tool.parse(arguments("{\"limit\":\"ten\"}")))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("AI_SERVICE_BAD_RESPONSE"));
        assertThatThrownBy(() -> tool.parse(json.getNodeFactory().textNode("search_kols")))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("AI_SERVICE_BAD_RESPONSE"));
    }

    private JsonNode arguments(String value) {
        try {
            return json.readTree(value);
        } catch (Exception ex) {
            throw new IllegalArgumentException(ex);
        }
    }
}
