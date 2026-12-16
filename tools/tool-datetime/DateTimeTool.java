///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.OutputStream;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/**
 * DateTimeTool — returns the current date/time for a given IANA timezone.
 *
 * Trigger event: capability.tool.datetime.now
 * Input payload:  {"name": "tool.datetime.now", "input": {"timezone": "America/Sao_Paulo", "format": "date"}}
 * Result payload: {"result": "2024-01-15"}  (when format=date)
 * Result payload: {"result": "2024-01-15T10:30:00-03:00"}  (default)
 */
public class DateTimeTool {

    public static void main(String[] args) throws Exception {
        System.out.println("[TOOL-DATETIME] Starting...");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, DateTimeTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);

        if (!"capability.tool.datetime.now".equals(event.type())) return;

        try {
            JsonNode payload  = KernelEvent.MAPPER.readTree(event.payload());
            JsonNode input    = payload.has("input") ? payload.get("input") : KernelEvent.MAPPER.createObjectNode();

            // Timezone: use host's zone when not given
            String tzId = input.hasNonNull("timezone") ? input.get("timezone").asText() : ZoneId.systemDefault().getId();

            ZoneId zone;
            try {
                zone = ZoneId.of(tzId.strip());
            } catch (Exception e) {                  // a wrong zone must not pass as the right time
                throw new IllegalArgumentException("unknown timezone '" + tzId
                        + "': use an IANA name such as America/Sao_Paulo, Europe/Lisbon or UTC");
            }

            // Format: "date" → YYYY-MM-DD; anything else → full ISO-8601 offset date-time
            String format = input.hasNonNull("format") ? input.get("format").asText() : "";
            ZonedDateTime now = ZonedDateTime.now(zone);
            String result;
            if ("date".equals(format)) {
                result = now.format(DateTimeFormatter.ISO_LOCAL_DATE);
            } else {
                result = now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            }

            String resultJson = KernelEvent.MAPPER.writeValueAsString(Map.of("result", result));

            PluginBase.publish(
                    KernelEvent.withCorrelation("capability.result", resultJson, "tool-datetime",
                            event.correlationId(), event.sessionId()),
                    out);
            log("Responded: " + result);

        } catch (Exception e) {
            String errPayload = KernelEvent.MAPPER.writeValueAsString(Map.of("reason", String.valueOf(e.getMessage())));
            PluginBase.publish(
                    KernelEvent.withCorrelation("capability.error", errPayload, "tool-datetime",
                            event.correlationId(), event.sessionId()),
                    out);
            log("ERROR: " + e.getMessage());
        }
    }

    static void log(String msg) {
        System.out.println("[TOOL-DATETIME] " + msg);
    }
}