package com.bmscomp.kates.config;

import jakarta.inject.Singleton;

import io.quarkus.jackson.JsonMapperBuilderCustomizer;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.ConstructorDetector;
import tools.jackson.databind.cfg.MapperBuilder;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads JSON as Jackson 2 did where Jackson 3, which came with Quarkus 4,
 * reads it differently without saying so.
 *
 * <p>A class with a no-argument constructor and a public one with arguments
 * is built through the second, so a field the request leaves out gets 0 or
 * null instead of the default its field declares: a scenario phase sent
 * without {@code targetThroughput} ran at 0, not at its spec's rate (-1).
 * And a request that leaves out, or sends null for, a record's int or
 * boolean is refused, where Jackson 2 read 0 or false and the record's own
 * defaults applied.
 *
 * <p>Quarkus applies it to the mapper it produces, after its own
 * {@code quarkus.jackson.*} settings; the mappers Kates builds itself to read
 * what it stored take {@link #mapper()}.
 */
@Singleton
public class Jackson2Reading implements JsonMapperBuilderCustomizer {

    public static <B extends MapperBuilder<?, B>> B apply(B builder) {
        return builder.disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .constructorDetector(ConstructorDetector.DEFAULT.withAllowImplicitWithDefaultConstructor(false));
    }

    public static ObjectMapper mapper() {
        return apply(JsonMapper.builder()).build();
    }

    @Override
    public void customize(JsonMapper.Builder builder) {
        apply(builder);
    }
}
