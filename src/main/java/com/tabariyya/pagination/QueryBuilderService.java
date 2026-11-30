package com.tabariyya.pagination;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.querydsl.core.BooleanBuilder;
import com.querydsl.core.types.*;
import com.querydsl.core.types.dsl.CollectionPath;
import com.querydsl.core.types.dsl.Expressions;
import com.querydsl.core.types.dsl.PathBuilder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class QueryBuilderService {

    private static final ObjectMapper objectMapper = new ObjectMapper();
    private final JacksonValueConverter converter = new JacksonValueConverter(objectMapper);

    private static final DateTimeFormatter dateTimeFormatter = new DateTimeFormatterBuilder()
            .appendPattern("yyyy-MM-dd'T'HH:mm:ss")
            .appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true)
            .toFormatter();

    private final Map<Class<?>, VirtualFields> virtualFields;

    public QueryBuilderService() {
        this(List.of());
    }

    /** With the {@link VirtualFields} the application declared as beans; none is fine. */
    @Autowired
    public QueryBuilderService(ObjectProvider<VirtualFields> virtualFields) {
        this(virtualFields.orderedStream().toList());
    }

    public QueryBuilderService(Collection<VirtualFields> virtualFields) {
        Map<Class<?>, VirtualFields> byEntity = new HashMap<>();
        for (VirtualFields fields : virtualFields) {
            VirtualFields merged = byEntity.computeIfAbsent(fields.entity(), VirtualFields::of);
            fields.fields().values().forEach(field -> register(merged, field));
        }
        this.virtualFields = Map.copyOf(byEntity);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void register(VirtualFields into, VirtualFields.VirtualField field) {
        into.field(field.name(), (Class) field.type(), (Expression) field.expression());
    }

    /** The virtual field registered on the entity under that name, if any. */
    public Optional<VirtualFields.VirtualField> virtualField(Class<?> entity, String name) {
        VirtualFields fields = entity == null ? null : virtualFields.get(entity);
        return fields == null ? Optional.empty() : fields.find(name);
    }

    /**
     * The virtual fields an ordering names, in its order, with the expression each is queried as.
     * {@link QuerySpec#fetchPage} selects these alongside the row, because the next cursor needs the
     * last row's value of each and the entity has no field to read it from.
     */
    public Map<String, Expression<?>> virtualSortExpressions(Class<?> entity, String orderingQuery) {
        try {
            Map<String, Expression<?>> expressions = new LinkedHashMap<>();
            if (orderingQuery == null || orderingQuery.isEmpty()) {
                return expressions;
            }
            decodeAndDeserialize(orderingQuery).fieldNames().forEachRemaining(name -> virtualField(entity, name)
                    .ifPresent(field -> expressions.put(name, field.expression())));
            return expressions;
        } catch (Throwable e) {
            throw new GenericQueryDslException(e);
        }
    }

    /**
     * A name from a request as something a query can use: the registered expression of a virtual
     * field, or the path of a real one.
     */
    private Target target(Class<?> entity, PathBuilder<?> root, String name) throws NoSuchFieldException {
        Optional<VirtualFields.VirtualField> virtual = virtualField(entity, name);
        if (virtual.isPresent()) {
            return new Target(virtual.get().expression(), virtual.get().type(), null);
        }
        ResolvedField resolved = FieldUtils.resolve(entity, name);
        return new Target(PathBuilders.get(root, resolved.path()), resolved.type(), resolved);
    }

    /** What a name is queried as, the type its values convert to, and the real field behind it, if one. */
    private record Target(Expression<?> expression, Class<?> type, ResolvedField field) {}

    public Predicate buildFilter(Class<?> entity, String query) {
        try {
            return predicateBuilder(entity, query);
        } catch (Throwable e) {
            throw new GenericQueryDslException(e);
        }
    }

    public OrderSpecifier<?>[] buildOrderSpecifier(Class<?> entity, String query) {
        try {
            return orderSpecifierBuilder(entity, query);
        } catch (Throwable e) {
            throw new GenericQueryDslException(e);
        }
    }

    /**
     * Rejects any filter or sort field that the response type does not declare,
     * so clients can only filter and order by fields they can see in the
     * response body. Must run on the client-provided sort, before
     * {@link #ensureIdTieBreaker} appends the internal id tie-breaker.
     */
    public void validateFieldsAgainstResponse(Class<?> responseType, String filterQuery, String orderingQuery) {
        validateFieldsAgainstResponse(responseType, null, filterQuery, orderingQuery);
    }

    /**
     * As {@link #validateFieldsAgainstResponse(Class, String, String)}, also accepting the virtual
     * fields registered on {@code entity}: the response does not carry them, and that is the point.
     */
    public void validateFieldsAgainstResponse(
            Class<?> responseType, Class<?> entity, String filterQuery, String orderingQuery) {
        try {
            if (filterQuery != null && !filterQuery.isEmpty()) {
                checkFilterFields(decodeAndDeserialize(filterQuery), responseType, entity);
            }
            if (orderingQuery != null && !orderingQuery.isEmpty()) {
                JsonNode root = decodeAndDeserialize(orderingQuery);
                if (root.isObject()) {
                    root.fieldNames()
                            .forEachRemaining(fieldName -> checkResponseField(responseType, entity, fieldName));
                }
            }
        } catch (UnknownResponseFieldException e) {
            throw e;
        } catch (Throwable e) {
            throw new GenericQueryDslException(e);
        }
    }

    private void checkFilterFields(JsonNode node, Class<?> responseType, Class<?> entity) {
        if (!node.isObject()) {
            return;
        }
        node.fields().forEachRemaining(entry -> {
            if (entry.getKey().startsWith("$")) {
                JsonNode value = entry.getValue();
                if (value.isArray()) {
                    value.forEach(item -> checkFilterFields(item, responseType, entity));
                } else {
                    checkFilterFields(value, responseType, entity);
                }
            } else {
                checkResponseField(responseType, entity, entry.getKey());
            }
        });
    }

    private void checkResponseField(Class<?> responseType, Class<?> entity, String fieldName) {
        if (virtualField(entity, fieldName).isPresent()) {
            return;
        }
        try {
            FieldUtils.resolve(responseType, fieldName);
        } catch (NoSuchFieldException e) {
            throw new UnknownResponseFieldException(
                    "Cannot filter or order by '" + fieldName + "': the response does not contain this field");
        }
    }

    /**
     * Appends {"id": 1} to the sort specification when "id" is not already present,
     * so that the ordering is total and keyset pagination never skips or repeats rows.
     */
    /**
     * The ordering as the caller wrote it, url-decoded and re-serialized so that it reads the same
     * way {@link #ensureIdTieBreaker} leaves the applied one - without adding the tie-breaker, since
     * this is meant to record what was asked for rather than what will run.
     */
    public String normalizeOrdering(String query) {
        try {
            return objectMapper.writeValueAsString(decodeAndDeserialize(query));
        } catch (Throwable e) {
            throw new GenericQueryDslException(e);
        }
    }

    public String ensureIdTieBreaker(String query) {
        try {
            JsonNode root = decodeAndDeserialize(query);
            if (!root.isObject()) {
                throw new IllegalArgumentException("Sort specification must be a JSON object");
            }
            ObjectNode sortNode = (ObjectNode) root;
            if (!sortNode.has("id")) {
                sortNode.put("id", 1);
            }
            return objectMapper.writeValueAsString(sortNode);
        } catch (Throwable e) {
            throw new GenericQueryDslException(e);
        }
    }

    /**
     * Builds the keyset predicate that selects rows strictly after the last seen row:
     * (f1 &gt; v1) OR (f1 = v1 AND f2 &gt; v2) OR ... with &gt;/&lt; chosen per field direction.
     */
    public Predicate buildKeysetPredicate(Class<?> entity, String orderingQuery, Map<String, Object> lastValues) {
        try {
            PathBuilder<?> pathBuilder = PathBuilders.of(entity);
            JsonNode root = decodeAndDeserialize(orderingQuery);

            List<Expression<?>> targets = new ArrayList<>();
            List<Order> orders = new ArrayList<>();
            List<Object> values = new ArrayList<>();

            Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String fieldName = entry.getKey();
                if (!lastValues.containsKey(fieldName)) {
                    throw new InvalidCursorException("Cursor is missing last value for sort field: " + fieldName);
                }
                Target target = target(entity, pathBuilder, fieldName);
                targets.add(target.expression());
                orders.add(entry.getValue().asInt() == 1 ? Order.ASC : Order.DESC);
                values.add(convertValue(lastValues.get(fieldName), target.type()));
            }

            BooleanBuilder keyset = new BooleanBuilder();
            for (int i = 0; i < targets.size(); i++) {
                BooleanBuilder branch = new BooleanBuilder();
                for (int j = 0; j < i; j++) {
                    branch.and(Expressions.predicate(
                            Ops.EQ,
                            targets.get(j),
                            ConstantImpl.create(values.get(j))
                    ));
                }
                Ops comparison = (orders.get(i) == Order.ASC) ? Ops.GT : Ops.LT;
                branch.and(Expressions.predicate(
                        comparison,
                        targets.get(i),
                        ConstantImpl.create(values.get(i))
                ));
                keyset.or(branch);
            }

            return keyset;
        } catch (InvalidCursorException e) {
            throw e;
        } catch (Throwable e) {
            throw new GenericQueryDslException(e);
        }
    }

    private OrderSpecifier<?>[] orderSpecifierBuilder(Class<?> entity, String query) throws Throwable {
        PathBuilder<?> pathBuilder = PathBuilders.of(entity);
        JsonNode root = decodeAndDeserialize(query);

        if (!root.isObject()) {
            throw new IllegalArgumentException("Sort specification must be a JSON object");
        }

        List<OrderSpecifier<?>> orderSpecifiers = new ArrayList<>();
        Iterator<Map.Entry<String, JsonNode>> fields = root.fields();

        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String fieldName = entry.getKey();
            JsonNode valueNode = entry.getValue();

            if (!valueNode.isInt()) {
                throw new IllegalArgumentException("Sort value for field '" + fieldName + "' must be 1 (ASC) or -1 (DESC)");
            }

            int sortValue = valueNode.asInt();
            if (sortValue != 1 && sortValue != -1) {
                throw new IllegalArgumentException("Invalid sort value for field '" + fieldName + "': must be 1 or -1");
            }

            Order order = (sortValue == 1) ? Order.ASC : Order.DESC;
            Expression<?> fieldPath = target(entity, pathBuilder, fieldName).expression();
            orderSpecifiers.add(new OrderSpecifier(order, fieldPath));
        }

        return orderSpecifiers.toArray(new OrderSpecifier[0]);
    }

    /**
     * Converts a MongoDB query language string to a Predicate.
     *
     * @param entity the name of the entity to query (e.g., "User")
     * @param query  the MongoDB query language string containing a $match clause
     * @return a {@link Predicate} representing the query conditions
     * @throws NoClassDefFoundError     if there is a capitalization typo in the class name (e.g., "User" vs "user")
     * @throws ClassNotFoundException   if the specified entity class cannot be found
     * @throws NoSuchFieldException     if the specified field does not exist in the entity class
     * @throws IllegalArgumentException if a type conversion fails (e.g., converting a String to a LocalDateTime);
     *                                  this can be resolved with a custom converter in the {@link #convertValue} method
     * @throws IllegalArgumentException if the operator is not compatible with either the field type or the value type
     * @throws ClassCastException       if the operator is not compatible with either the field type or the value type
     */
    private Predicate predicateBuilder(Class<?> entity, String query) throws Throwable {
        PathBuilder<?> pathBuilder = PathBuilders.of(entity);
        JsonNode root = decodeAndDeserialize(query);
        return processNode(root, pathBuilder, entity);
    }

    private Object convertValue(Object rawValue, Class<?> targetType) {

        return converter.convertValue(rawValue,targetType);
    }

    private Predicate processNode(JsonNode node, PathBuilder<?> pathBuilder, Class<?> entityClass) throws Exception {
        if (!node.isObject()) {
            throw new IllegalArgumentException("Expected an object node");
        }

        BooleanBuilder builder = new BooleanBuilder();

        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            JsonNode value = entry.getValue();

            Predicate predicate;

            if (key.startsWith("$")) {
                if ("$and".equals(key)) {
                    predicate = processAndOperator(value, pathBuilder, entityClass);
                } else if ("$or".equals(key)) {
                    predicate = processOrOperator(value, pathBuilder, entityClass);
                } else if ("$nor".equals(key)) {
                    predicate = processNorOperator(value, pathBuilder, entityClass);
                } else if ("$not".equals(key)) {
                    predicate = processNotOperator(value, pathBuilder, entityClass);
                } else {
                    throw new IllegalArgumentException("Unsupported operator: " + key);
                }
            } else {
                predicate = processFieldCondition(key, value, pathBuilder, entityClass);
            }

            builder.and(predicate);
        }

        return builder;
    }

    private Predicate processAndOperator(JsonNode array, PathBuilder<?> pathBuilder, Class<?> entityClass) throws Exception {
        if (!array.isArray()) {
            throw new IllegalArgumentException("$and requires an array");
        }

        BooleanBuilder builder = new BooleanBuilder();

        for (JsonNode item : array) {
            Predicate predicate = processNode(item, pathBuilder, entityClass);
            builder.and(predicate);
        }

        return builder;
    }

    private Predicate processOrOperator(JsonNode array, PathBuilder<?> pathBuilder, Class<?> entityClass) throws Exception {
        if (!array.isArray()) {
            throw new IllegalArgumentException("$or requires an array");
        }

        BooleanBuilder builder = new BooleanBuilder();

        for (JsonNode item : array) {
            Predicate predicate = processNode(item, pathBuilder, entityClass);
            builder.or(predicate);
        }

        return builder;
    }

    private Predicate processNorOperator(JsonNode array, PathBuilder<?> pathBuilder, Class<?> entityClass) throws Exception {
        return processOrOperator(array, pathBuilder, entityClass).not();
    }

    private Predicate processNotOperator(JsonNode array, PathBuilder<?> pathBuilder, Class<?> entityClass) throws Exception {
        return processNode(array, pathBuilder, entityClass).not();
    }

    private Predicate processFieldCondition(String fieldName, JsonNode condition, PathBuilder<?> pathBuilder, Class<?> entityClass) throws Exception {
        Target target = target(entityClass, pathBuilder, fieldName);
        ResolvedField resolved = target.field();
        Expression<?> fieldPath = target.expression();
        // A real field converts its values to its declared type, as it always has; a virtual one to
        // the type it was registered with.
        Class<?> valueType = resolved != null ? resolved.field().getType() : target.type();

        if (resolved != null && Collection.class.isAssignableFrom(resolved.field().getType())) {
            return processCollectionCondition(fieldName, condition, pathBuilder, resolved);
        }

        if (condition.isNull()) {
            return Expressions.predicate(Ops.IS_NULL, fieldPath);
        }

        if (!condition.isObject()) {
            Object convertedValue = convertValue(condition.asText(), valueType);
            return Expressions.predicate(
                    Ops.EQ,
                    fieldPath,
                    ConstantImpl.create(convertedValue)
            );
        }

        Iterator<Map.Entry<String, JsonNode>> operators = condition.fields();
        if (!operators.hasNext()) {
            throw new IllegalArgumentException("Empty condition for field: " + fieldName);
        }

        Map.Entry<String, JsonNode> entry = operators.next();
        String operatorKey = entry.getKey();
        JsonNode valueNode = entry.getValue();

        if (valueNode.isNull()) {
            if ("$eq".equals(operatorKey)) {
                return Expressions.predicate(Ops.IS_NULL, fieldPath);
            }
            if ("$ne".equals(operatorKey)) {
                return Expressions.predicate(Ops.IS_NOT_NULL, fieldPath);
            }
            if (!"$not".equals(operatorKey)) {
                throw new IllegalArgumentException(operatorKey + " does not accept null for field: " + fieldName);
            }
        }

        if ("$not".equals(operatorKey)) {
            return processFieldCondition(fieldName, valueNode, pathBuilder, entityClass).not();
        }

        if ("$regex".equals(operatorKey)) {
            String regex = valueNode.asText();

            return Expressions.booleanTemplate(
                    "function('regex_matches_ic', {0}, {1}) = true",
                    fieldPath,
                    ConstantImpl.create(regex)
            );
        }

        if ("$similar".equals(operatorKey)) {
            if (valueType != String.class) {
                throw new IllegalArgumentException(
                        "$similar is only supported on text fields, but '" + fieldName + "' is "
                                + valueType.getSimpleName());
            }
            if (!valueNode.isTextual()) {
                throw new IllegalArgumentException("$similar requires a string term for field: " + fieldName);
            }

            String term = valueNode.asText();
            if (term.isBlank()) {
                throw new IllegalArgumentException("$similar requires a non-blank term for field: " + fieldName);
            }

            return Expressions.booleanTemplate(
                    "function('trgm_similar', {0}, {1}) = true",
                    fieldPath,
                    ConstantImpl.create(term)
            );
        }

        if ("$within".equals(operatorKey)) {
            if (!valueNode.isArray() || valueNode.size() != 3
                    || !valueNode.get(0).isNumber() || !valueNode.get(1).isNumber() || !valueNode.get(2).isNumber()) {
                throw new IllegalArgumentException(
                        "$within requires [latitude, longitude, radiusKm] for field: " + fieldName);
            }

            double latitude = valueNode.get(0).asDouble();
            double longitude = valueNode.get(1).asDouble();
            double radiusKm = valueNode.get(2).asDouble();
            if (latitude < -90 || latitude > 90) {
                throw new IllegalArgumentException("$within requires a latitude between -90 and 90 for field: " + fieldName);
            }
            if (longitude < -180 || longitude > 180) {
                throw new IllegalArgumentException(
                        "$within requires a longitude between -180 and 180 for field: " + fieldName);
            }
            if (radiusKm <= 0) {
                throw new IllegalArgumentException("$within requires a positive radiusKm for field: " + fieldName);
            }

            return Expressions.booleanTemplate(
                    "function('st_dwithin', {0}, function('st_geogfromtext', {1}), {2}) = true",
                    fieldPath,
                    ConstantImpl.create("SRID=4326;POINT(" + longitude + " " + latitude + ")"),
                    ConstantImpl.create(radiusKm * 1000)
            );
        }

        Ops queryDslOp = mapMongoOperator(operatorKey);

        if (queryDslOp == Ops.IN || queryDslOp == Ops.NOT_IN) {
            if (!valueNode.isArray()) {
                throw new IllegalArgumentException(operatorKey + " requires an array");
            }
            List<Object> values = new ArrayList<>();
            for (JsonNode element : valueNode) {
                Object convertedElement = convertValue(parseMongoValue(element), valueType);
                values.add(convertedElement);
            }
            return Expressions.predicate(
                    queryDslOp,
                    fieldPath,
                    ConstantImpl.create(values)
            );
        } else {
            Object convertedValue = convertValue(parseMongoValue(valueNode), valueType);
            return Expressions.predicate(
                    queryDslOp,
                    fieldPath,
                    ConstantImpl.create(convertedValue)
            );
        }
    }

    /**
     * Filters on a collection field (a {@code Set<Gender>} element collection, say) the way MongoDB
     * filters on an array: the operators test the collection's elements, not the collection itself.
     *
     * <ul>
     *   <li>{@code "MALE"} or {@code {"$eq":"MALE"}}: the collection contains {@code MALE}.</li>
     *   <li>{@code {"$ne":"MALE"}}: it does not contain {@code MALE}.</li>
     *   <li>{@code {"$in":["MALE","FEMALE"]}}: it contains at least one of them.</li>
     *   <li>{@code {"$nin":["MALE","FEMALE"]}}: it contains none of them.</li>
     *   <li>{@code {"$not":{...}}}: the negation of any of the above.</li>
     * </ul>
     *
     * <p>Values are converted to the element type, read from the field's generic signature. Converting
     * them to the field's own type, as the scalar path does, would ask Jackson to turn {@code "MALE"}
     * into a {@code Set}.
     */
    private Predicate processCollectionCondition(
            String fieldName, JsonNode condition, PathBuilder<?> pathBuilder, ResolvedField resolved) {
        CollectionPath<Object, ?> collection = collectionPath(pathBuilder, resolved);

        if (condition.isNull()) {
            throw new IllegalArgumentException("Collection field '" + fieldName + "' cannot be compared to null");
        }

        if (!condition.isObject()) {
            return collection.contains(elementValue(condition, collection));
        }

        Iterator<Map.Entry<String, JsonNode>> operators = condition.fields();
        if (!operators.hasNext()) {
            throw new IllegalArgumentException("Empty condition for field: " + fieldName);
        }

        Map.Entry<String, JsonNode> entry = operators.next();
        String operatorKey = entry.getKey();
        JsonNode valueNode = entry.getValue();

        switch (operatorKey) {
            case "$not":
                return processCollectionCondition(fieldName, valueNode, pathBuilder, resolved).not();
            case "$eq":
                return collection.contains(elementValue(valueNode, collection));
            case "$ne":
                return collection.contains(elementValue(valueNode, collection)).not();
            case "$in":
                return containsAnyOf(fieldName, operatorKey, valueNode, collection);
            case "$nin":
                return containsAnyOf(fieldName, operatorKey, valueNode, collection).not();
            default:
                throw new IllegalArgumentException(
                        operatorKey + " is not supported on collection field: " + fieldName);
        }
    }

    private Predicate containsAnyOf(
            String fieldName, String operatorKey, JsonNode valueNode, CollectionPath<Object, ?> collection) {
        if (!valueNode.isArray() || valueNode.isEmpty()) {
            throw new IllegalArgumentException(operatorKey + " requires a non-empty array for field: " + fieldName);
        }

        List<Predicate> contains = new ArrayList<>();
        for (JsonNode element : valueNode) {
            contains.add(collection.contains(elementValue(element, collection)));
        }
        return ExpressionUtils.anyOf(contains);
    }

    private Object elementValue(JsonNode valueNode, CollectionPath<Object, ?> collection) {
        if (valueNode.isNull() || valueNode.isContainerNode()) {
            throw new IllegalArgumentException(
                    "Expected a single value for collection field: " + collection.getMetadata().getName());
        }
        return convertValue(parseMongoValue(valueNode), collection.getElementType());
    }

    @SuppressWarnings("unchecked")
    private static CollectionPath<Object, ?> collectionPath(PathBuilder<?> root, ResolvedField resolved) {
        Type generic = resolved.field().getGenericType();
        if (!(generic instanceof ParameterizedType parameterized)
                || !(parameterized.getActualTypeArguments()[0] instanceof Class<?> elementType)) {
            throw new IllegalArgumentException(
                    "Cannot filter on collection field '" + resolved.path() + "' without a concrete element type");
        }

        String path = resolved.path();
        int lastDot = path.lastIndexOf('.');
        PathBuilder<?> parent = lastDot < 0 ? root : PathBuilders.get(root, path.substring(0, lastDot));
        return (CollectionPath<Object, ?>) (CollectionPath<?, ?>)
                parent.getCollection(path.substring(lastDot + 1), elementType);
    }

    private Ops mapMongoOperator(String mongoOp) {
        switch (mongoOp) {
            case "$eq": return Ops.EQ;
            case "$ne": return Ops.NE;
            case "$gt": return Ops.GT;
            case "$gte": return Ops.GOE;
            case "$lt": return Ops.LT;
            case "$lte": return Ops.LOE;
            case "$in": return Ops.IN;
            case "$nin": return Ops.NOT_IN;
            case "$contains": return Ops.STRING_CONTAINS_IC;
            default: throw new IllegalArgumentException("Unsupported operator: " + mongoOp);
        }
    }

    private Object parseMongoValue(JsonNode valueNode) {
        if (!valueNode.isTextual()) {
            return valueNode.asText();
        }
        String text = valueNode.asText();
        Pattern datePattern = Pattern.compile("new\\s+Date\\(\"([^\"]+)\"\\)");
        Matcher matcher = datePattern.matcher(text);
        return matcher.find() ? matcher.group(1) : text;
    }

    private JsonNode decodeAndDeserialize(String query) throws Exception {
        String urlDecodedQuery = URLDecoder.decode(query, StandardCharsets.UTF_8.name());
        return objectMapper.readTree(urlDecodedQuery);
    }
}
