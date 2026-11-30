package dev.dotarec;

import tools.jackson.databind.json.JsonMapper;

/**
 * The mapper tests stand in for production's with: Jackson 3 configured with Jackson 2's defaults,
 * as {@code spring.jackson.use-jackson2-defaults} gives the injected mapper and the hand-built ones
 * use. A bare {@code new ObjectMapper()} has Jackson 3's defaults instead (nulls fail for primitives,
 * properties sort alphabetically, enums write their {@code toString()}), so a test using one could
 * pass or fail where production wouldn't.
 */
public final class TestJson {

    private TestJson() {}

    public static JsonMapper mapper() {
        return JsonMapper.builderWithJackson2Defaults().build();
    }
}
