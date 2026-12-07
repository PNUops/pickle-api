package kr.ac.pusan.pickle.common.openapi;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.TypeFilter;

/**
 * Derives the response nullability contract from the Java records themselves:
 * every record component is {@code required} unless it is annotated
 * {@code @org.jspecify.annotations.Nullable} (TYPE_USE — swagger-core cannot
 * read it, so this customizer applies it via reflection after model
 * resolution).
 *
 * <p>Scope is limited to components reachable from operation responses, so
 * request bodies keep their bean-validation-driven ({@code @NotNull})
 * required sets and optional PATCH fields stay optional. Nullable components
 * additionally gain the JSON-Schema {@code "null"} type (scalar props) or an
 * {@code anyOf [ref, null]} wrapper (ref props), matching how Jackson always
 * serializes the field with an explicit {@code null}.</p>
 *
 * <p>Fail-fast guarantees: a response-reachable object schema whose name
 * cannot be mapped to exactly one record class aborts spec generation —
 * silent coverage gaps or simple-name collisions would corrupt the published
 * contract (schema names are the Java simple names by design).</p>
 */
final class NullabilityOpenApiCustomizer {

    private static final String BASE_PACKAGE = "kr.ac.pusan.pickle";

    /** Schemas defined by hand in {@link OpenApiConfig}, not backed by a record. */
    private static final Set<String> HAND_DEFINED = Set.of("Problem");

    /** Generic page envelope: schema name pattern {@code PageResponse<Element>}. */
    /** This presence-tracking change is also returned as a saved partial request. */
    private static final Set<String> PARTIAL_RESPONSE_CLASSES = Set.of("AdminBulkLlmKeyLimitsChange");

    private static final String PAGE_PREFIX = "PageResponse";
    private static final String CURSOR_PAGE_PREFIX = "CursorPageResponse";

    /** Maps a generic envelope schema ({@code PageResponseX}) to its record's simple name. */
    private static String envelopeLookup(String schemaName) {
        for (String prefix : List.of(PAGE_PREFIX, CURSOR_PAGE_PREFIX)) {
            if (schemaName.startsWith(prefix)) {
                return prefix;
            }
        }
        return schemaName;
    }

    private NullabilityOpenApiCustomizer() {
    }

    static void apply(OpenAPI openApi) {
        Map<String, Schema> schemas = openApi.getComponents().getSchemas();
        if (schemas == null) {
            return;
        }
        Map<String, List<Class<?>>> index = recordIndex();
        Set<String> responseReachable = reachableFromResponses(openApi, schemas);
        for (String name : responseReachable) {
            if (HAND_DEFINED.contains(name)) {
                continue;
            }
            Schema<?> schema = schemas.get(name);
            if (schema == null || schema.getEnum() != null || schema.getProperties() == null) {
                continue; // enums and property-less schemas carry no required[]
            }
            Class<?> record = resolveRecord(name, index);
            applyToSchema(name, schema, record);
        }

        // Request-side nullability: an optional (not bean-validation-required)
        // request field accepts an explicit null — Jackson binds it as-is and
        // several PATCH bodies rely on null-means-clear semantics. Emit the
        // null union so typed clients can send it. required[] stays as
        // computed from @NotNull/@NotBlank; response-shared schemas keep the
        // response rule.
        for (String name : reachableFromRequests(openApi, schemas)) {
            if (responseReachable.contains(name) || HAND_DEFINED.contains(name)) {
                continue;
            }
            Schema<?> schema = schemas.get(name);
            if (schema == null || schema.getEnum() != null || schema.getProperties() == null) {
                continue;
            }
            // @Schema(nullable = true) on an enum or object property renders as
            // "$ref" plus a sibling "type: null", which JSON Schema reads as
            // both at once and generated clients drop; rewrite it to the same
            // anyOf wrapper the @Nullable path emits.
            for (Map.Entry<String, Schema> entry : List.copyOf(
                    ((Map<String, Schema>) schema.getProperties()).entrySet())) {
                Schema<?> prop = entry.getValue();
                if (prop.get$ref() != null && prop.getTypes() != null
                        && prop.getTypes().contains("null")) {
                    markNullable(prop, schema, entry.getKey());
                }
            }
            List<Class<?>> candidates = index.getOrDefault(
                    envelopeLookup(name), List.of());
            if (candidates.size() == 1 && candidates.get(0).isRecord()) {
                // Records: nullability is an explicit @Nullable opt-in, exactly
                // like responses — an optional-but-non-null field (e.g. a port
                // whose omission means "default") must NOT accept null.
                // required[] stays as computed from bean validation.
                for (RecordComponent component : candidates.get(0).getRecordComponents()) {
                    Schema<?> prop = (Schema<?>) schema.getProperties().get(component.getName());
                    if (prop == null) {
                        continue;
                    }
                    freeFormIfJsonNode(component, prop);
                    if (component.getAnnotatedType().isAnnotationPresent(Nullable.class)) {
                        markNullable(prop, schema, component.getName());
                    }
                }
            } else if (candidates.size() == 1) {
                // Presence-tracking request CLASSES (UpdateOrgRequest etc.):
                // same explicit @Nullable opt-in, read from the declared
                // fields — "optional" alone does not imply null-accepting
                // (e.g. a name whose omission means "keep").
                for (java.lang.reflect.Field field : candidates.get(0).getDeclaredFields()) {
                    Schema<?> prop = (Schema<?>) schema.getProperties().get(field.getName());
                    if (prop != null
                            && field.getAnnotatedType().isAnnotationPresent(Nullable.class)
                            && !field.isAnnotationPresent(NonNullWhenPresent.class)) {
                        markNullable(prop, schema, field.getName());
                    }
                }
            }
        }
    }

    /** Every schema name reachable from any operation request body via $refs. */
    private static Set<String> reachableFromRequests(OpenAPI openApi, Map<String, Schema> schemas) {
        Set<String> reachable = new LinkedHashSet<>();
        if (openApi.getPaths() == null) {
            return reachable;
        }
        openApi.getPaths().values().forEach(pathItem ->
                pathItem.readOperations().forEach(op -> {
                    if (op.getRequestBody() == null || op.getRequestBody().getContent() == null) {
                        return;
                    }
                    op.getRequestBody().getContent().values()
                            .forEach(mt -> walk(mt.getSchema(), schemas, reachable));
                }));
        return reachable;
    }

    private static void applyToSchema(String name, Schema<?> schema, Class<?> record) {
        if (!record.isRecord()) {
            if (!PARTIAL_RESPONSE_CLASSES.contains(name)) {
                throw new IllegalStateException("response class has no declared partial-field policy: " + name);
            }
            // A saved partial request preserves omission. Its fields stay optional,
            // while explicit nulls follow the same opt-in as the request.
            for (java.lang.reflect.Field field : record.getDeclaredFields()) {
                Schema<?> prop = (Schema<?>) schema.getProperties().get(field.getName());
                if (prop != null && field.getAnnotatedType().isAnnotationPresent(Nullable.class)
                        && !field.isAnnotationPresent(NonNullWhenPresent.class)) {
                    markNullable(prop, schema, field.getName());
                }
            }
            return;
        }
        Set<String> props = schema.getProperties().keySet();
        List<String> required = new ArrayList<>();
        for (RecordComponent component : record.getRecordComponents()) {
            if (!props.contains(component.getName())) {
                continue; // e.g. @JsonIgnore or naming strategy mismatch
            }
            freeFormIfJsonNode(component, (Schema<?>) schema.getProperties().get(component.getName()));
            boolean nullable = component.getAnnotatedType().isAnnotationPresent(Nullable.class);
            if (nullable) {
                markNullable((Schema<?>) schema.getProperties().get(component.getName()),
                        schema, component.getName());
            } else {
                required.add(component.getName());
            }
        }
        schema.setRequired(required);
    }

    /**
     * A {@code JsonNode}-typed component (or a map of them) holds ARBITRARY
     * JSON, scalars included — springdoc still emits {@code type: object} for
     * it, which typed clients render as an empty object. Strip the type so the
     * property is a true free-form schema ({@code unknown} on the client).
     */
    private static void freeFormIfJsonNode(RecordComponent component, Schema<?> prop) {
        if (prop == null) {
            return;
        }
        if (component.getType() == tools.jackson.databind.JsonNode.class) {
            clearType(prop);
        } else if (Map.class.isAssignableFrom(component.getType())
                && prop.getAdditionalProperties() instanceof Schema<?> ap
                && component.getGenericType() instanceof java.lang.reflect.ParameterizedType pt
                && pt.getActualTypeArguments().length == 2
                && pt.getActualTypeArguments()[1] == tools.jackson.databind.JsonNode.class) {
            clearType(ap);
        }
    }

    private static void clearType(Schema<?> schema) {
        schema.setType(null);
        schema.setTypes(null);
        schema.setProperties(null);
    }

    /** Adds the JSON-Schema {@code "null"} type; refs get an anyOf wrapper. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void markNullable(Schema<?> prop, Schema<?> owner, String propName) {
        if (prop.get$ref() != null) {
            Schema refPart = new Schema<>();
            refPart.set$ref(prop.get$ref());
            Schema nullPart = new Schema<>();
            nullPart.addType("null");
            Schema wrapper = new Schema<>();
            wrapper.setAnyOf(List.of(refPart, nullPart));
            wrapper.setDescription(prop.getDescription());
            ((Map<String, Schema>) owner.getProperties()).put(propName, wrapper);
        } else if (prop.getType() != null || prop.getTypes() != null) {
            prop.addType("null");
        }
        // A free-form schema (no type at all) already admits null — leave it.
    }

    /** Every schema name reachable from any operation response via $refs. */
    private static Set<String> reachableFromResponses(OpenAPI openApi, Map<String, Schema> schemas) {
        Set<String> reachable = new LinkedHashSet<>();
        if (openApi.getPaths() == null) {
            return reachable;
        }
        openApi.getPaths().values().forEach(pathItem ->
                pathItem.readOperations().forEach(op -> {
                    if (op.getResponses() == null) {
                        return;
                    }
                    for (ApiResponse response : op.getResponses().values()) {
                        if (response.getContent() == null) {
                            continue;
                        }
                        response.getContent().values()
                                .forEach(mt -> walk(mt.getSchema(), schemas, reachable));
                    }
                }));
        return reachable;
    }

    private static void walk(Schema<?> schema, Map<String, Schema> schemas, Set<String> reachable) {
        if (schema == null) {
            return;
        }
        if (schema.get$ref() != null) {
            String name = schema.get$ref().substring(schema.get$ref().lastIndexOf('/') + 1);
            if (reachable.add(name)) {
                walk(schemas.get(name), schemas, reachable);
            }
            return;
        }
        nvl(schema.getAllOf()).forEach(sub -> walk(sub, schemas, reachable));
        nvl(schema.getAnyOf()).forEach(sub -> walk(sub, schemas, reachable));
        nvl(schema.getOneOf()).forEach(sub -> walk(sub, schemas, reachable));
        if (schema.getItems() != null) {
            walk(schema.getItems(), schemas, reachable);
        }
        if (schema.getProperties() != null) {
            schema.getProperties().values().forEach(p -> walk((Schema<?>) p, schemas, reachable));
        }
        if (schema.getAdditionalProperties() instanceof Schema<?> ap) {
            walk(ap, schemas, reachable);
        }
    }

    private static List<Schema> nvl(List<Schema> list) {
        return list != null ? list : List.of();
    }

    /** simpleName → record classes (nested records are scanned as own resources). */
    private static Map<String, List<Class<?>>> recordIndex() {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false) {
                    @Override
                    protected boolean isCandidateComponent(AnnotatedBeanDefinition beanDefinition) {
                        return true; // include nested (non-independent) records
                    }
                };
        // Records (schema-backing DTOs) plus the few presence-tracking request
        // CLASSES (…Request) that back PATCH bodies.
        TypeFilter recordFilter = (metadataReader, metadataReaderFactory) ->
                "java.lang.Record".equals(metadataReader.getClassMetadata().getSuperClassName())
                        || metadataReader.getClassMetadata().getClassName().endsWith("Request")
                        || PARTIAL_RESPONSE_CLASSES.stream().anyMatch(name -> metadataReader.getClassMetadata()
                                .getClassName().endsWith("." + name));
        scanner.addIncludeFilter(recordFilter);
        Map<String, List<Class<?>>> index = new HashMap<>();
        for (BeanDefinition bd : scanner.findCandidateComponents(BASE_PACKAGE)) {
            try {
                Class<?> clazz = Class.forName(bd.getBeanClassName(), false,
                        NullabilityOpenApiCustomizer.class.getClassLoader());
                index.computeIfAbsent(clazz.getSimpleName(), k -> new ArrayList<>()).add(clazz);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("record class vanished: " + bd.getBeanClassName(), e);
            }
        }
        return index;
    }

    private static Class<?> resolveRecord(String schemaName, Map<String, List<Class<?>>> index) {
        String lookup = envelopeLookup(schemaName);
        List<Class<?>> candidates = index.getOrDefault(lookup, List.of());
        if (candidates.size() == 1) {
            return candidates.get(0);
        }
        if (candidates.isEmpty()) {
            throw new IllegalStateException("response schema '" + schemaName
                    + "' has no matching record class — nullability contract would be silently lost");
        }
        throw new IllegalStateException("response schema '" + schemaName
                + "' maps to multiple records " + candidates
                + " — schema names must be unambiguous Java simple names");
    }
}
