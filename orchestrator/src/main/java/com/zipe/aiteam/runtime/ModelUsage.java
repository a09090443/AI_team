package com.zipe.aiteam.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

public record ModelUsage(String actual, Long input, Long output, Long read, Long write, Long reasoning, Double cost) {
    private static Long count(JsonNode node, String name) {
        var n = node.path(name);
        return n.isIntegralNumber() && n.canConvertToLong() && n.asLong() >= 0 ? n.asLong() : null;
    }

    static List<ModelUsage> claude(JsonNode root) {
        var rows = new ArrayList<ModelUsage>();
        var models = root.path("modelUsage");
        if (models.isObject()) models.fields().forEachRemaining(e -> {
            var n = e.getValue();
            rows.add(new ModelUsage(e.getKey(), count(n,"inputTokens"), count(n,"outputTokens"),
                    count(n,"cacheReadInputTokens"), count(n,"cacheCreationInputTokens"), null,
                    n.path("costUSD").isNumber() ? n.path("costUSD").asDouble() : null));
        });
        if (rows.isEmpty() && root.path("usage").isObject()) {
            var n = root.path("usage");
            rows.add(new ModelUsage(null,count(n,"input_tokens"),count(n,"output_tokens"),
                    count(n,"cache_read_input_tokens"),count(n,"cache_creation_input_tokens"),null,null));
        }
        return rows;
    }

    static ModelUsage codex(JsonNode n) {
        return new ModelUsage(null,count(n,"input_tokens"),count(n,"output_tokens"),
                count(n,"cached_input_tokens"),null,count(n,"reasoning_output_tokens"),null);
    }

    static ModelUsage openCode(JsonNode n) {
        return new ModelUsage(null,count(n,"input"),count(n,"output"),count(n.path("cache"),"read"),
                count(n.path("cache"),"write"),count(n,"reasoning"),null);
    }
}
