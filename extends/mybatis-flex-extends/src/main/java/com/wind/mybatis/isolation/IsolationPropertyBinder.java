package com.wind.mybatis.isolation;

import com.mybatisflex.annotation.Column;
import com.wind.integration.core.enums.DataIsolationDimensions;
import com.wind.mybatis.encrypt.AbstractEncryptBaseTypeHandler;
import com.wind.mybatis.isolation.DataIsolationStrategy.Condition;
import com.wind.mybatis.isolation.DataIsolationStrategy.EntityMetadata;
import com.wind.mybatis.isolation.DataIsolationStrategy.FieldRule;
import com.wind.mybatis.isolation.DataIsolationStrategy.QueryContext;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.TypeHandler;
import org.apache.ibatis.type.UnknownTypeHandler;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.core.ResolvableType;
import org.springframework.core.convert.ConversionService;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 将字段规则绑定到实体持久化属性，按列映射生成参数化条件。仅缓存不随请求变化的绑定信息。
 *
 * @author wuxp
 * @since 2026-12-24
 */
@NullMarked
final class IsolationPropertyBinder {

    private static final ConversionService PARAMETER_CONVERSIONS = DefaultConversionService.getSharedInstance();

    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private static final int MAX_IN_VALUES = 1000;

    // 不同工厂可以给同一属性映射不同的物理列。
    private static final ClassValue<Map<PropertyKey, PropertySpec>> PROPERTIES = new ClassValue<>() {
        @Override
        protected Map<PropertyKey, PropertySpec> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    private final List<FieldRule> defaults;

    private final List<FieldRule> rules;

    IsolationPropertyBinder(List<FieldRule> defaults, List<FieldRule> rules) {
        Map<Class<?>, Set<DataIsolationDimensions>> dimensions = new LinkedHashMap<>();
        Map<Class<?>, Set<String>> fields = new LinkedHashMap<>();
        for (FieldRule rule : rules) {
            if (rule.dimension() != null) {
                Set<DataIsolationDimensions> entityDimensions = dimensions.computeIfAbsent(rule.entityType(),
                        ignored -> EnumSet.noneOf(DataIsolationDimensions.class));
                if (!entityDimensions.add(rule.dimension())) {
                    throw new IllegalArgumentException("Duplicate isolation rule: " + rule.entityType().getName() + "." + rule.dimension());
                }
            }
            if (!fields.computeIfAbsent(rule.entityType(), ignored -> new HashSet<>()).add(rule.property())) {
                throw new IllegalArgumentException("Duplicate isolation field: " + rule.entityType().getName() + "." + rule.property());
            }
        }
        this.defaults = List.copyOf(defaults);
        this.rules = List.copyOf(rules);
    }

    static void validateProperty(String property) {
        if (!IDENTIFIER_PATTERN.matcher(property).matches()) {
            throw new IllegalArgumentException("Isolation property must be a simple identifier");
        }
    }

    static String column(EntityMetadata entity, String property) {
        String column = entity.propertyColumns().get(property);
        if (column == null || !IDENTIFIER_PATTERN.matcher(column).matches()) {
            throw new IllegalArgumentException("Missing or unsupported isolation column mapping: " + entity.type().getName() + "." + property);
        }
        return column;
    }

    Map<FieldRule, PropertySpec> bind(EntityMetadata entity, Set<String> groupedProperties) {
        Map<DataIsolationDimensions, List<FieldRule>> candidates = new EnumMap<>(DataIsolationDimensions.class);
        List<FieldRule> ordinary = new ArrayList<>();
        for (FieldRule rule : rules) {
            if (!rule.entityType().isAssignableFrom(entity.type())) {
                continue;
            }
            if (rule.dimension() == null) {
                ordinary.add(rule);
            } else {
                candidates.computeIfAbsent(rule.dimension(), ignored -> new ArrayList<>()).add(rule);
            }
        }
        for (FieldRule rule : defaults) {
            if (rule.entityType().isAssignableFrom(entity.type())) {
                candidates.putIfAbsent(rule.dimension(), List.of(rule));
            }
        }

        List<FieldRule> selected = new ArrayList<>();
        candidates.forEach((dimension, matches) -> selected.add(selectRule(entity, dimension, matches)));
        selected.addAll(ordinary);
        Map<FieldRule, PropertySpec> result = new LinkedHashMap<>();
        for (FieldRule rule : selected) {
            result.put(rule, propertySpec(entity, rule.property()));
        }
        for (String property : groupedProperties) {
            propertySpec(entity, property);
        }
        return Collections.unmodifiableMap(result);
    }

    private FieldRule selectRule(EntityMetadata entity, DataIsolationDimensions dimension, List<FieldRule> candidates) {
        // 互不包含的类型不能靠配置顺序决定优先级。
        List<FieldRule> mostSpecific = candidates.stream()
                .filter(candidate -> candidates.stream().noneMatch(other -> candidate != other
                        && candidate.entityType().isAssignableFrom(other.entityType())))
                .toList();
        if (mostSpecific.size() != 1) {
            throw new IllegalArgumentException("Ambiguous isolation rules: " + entity.type().getName() + "." + dimension);
        }
        return mostSpecific.getFirst();
    }

    static PropertySpec propertySpec(EntityMetadata entity, String property) {
        PropertyKey key = new PropertyKey(property, column(entity, property));
        return PROPERTIES.get(entity.type()).computeIfAbsent(key, mapping -> resolveProperty(entity.type(), mapping));
    }

    private static PropertySpec resolveProperty(Class<?> entityType, PropertyKey key) {
        Field field = ReflectionUtils.findField(entityType, key.property());
        if (field == null) {
            throw new IllegalArgumentException("Missing isolation entity property: " + entityType.getName() + "." + key.property());
        }
        Class<?> javaType = ResolvableType.forField(field, entityType).resolve(field.getType());
        Column column = field.getAnnotation(Column.class);
        if (column == null || column.typeHandler() == UnknownTypeHandler.class) {
            return new PropertySpec(key.column(), javaType, null, null);
        }
        if (AbstractEncryptBaseTypeHandler.class.isAssignableFrom(column.typeHandler())) {
            throw new IllegalArgumentException("Encrypted column cannot be used as SQL isolation property: "
                    + entityType.getName() + "." + key.property());
        }
        // Flex 的注解声明使用原始 TypeHandler，参数类型由实体字段解析。
        @SuppressWarnings("unchecked")
        Class<? extends TypeHandler<?>> handler = (Class<? extends TypeHandler<?>>) column.typeHandler();
        JdbcType jdbcType = column.jdbcType();
        return new PropertySpec(key.column(), javaType, handler, jdbcType == JdbcType.UNDEFINED ? null : jdbcType);
    }

    private record PropertyKey(String property, String column) {
    }

    record PropertySpec(String column, Class<?> javaType, @Nullable Class<? extends TypeHandler<?>> handler,
                        @Nullable JdbcType jdbcType) {

        Condition matchScope(QueryContext context, String property, List<?> values) {
            validateValueCount(property, values);
            for (Object value : values) {
                if (!ClassUtils.isAssignableValue(javaType, value)) {
                    throw new IllegalArgumentException("Isolation scope value type does not match property: "
                            + context.entity().type().getName() + "." + property);
                }
            }
            return match(context.qualifier(), values);
        }

        Condition matchReferences(QueryContext context, String property, List<?> values) {
            validateValueCount(property, values);
            List<Object> parameters = new ArrayList<>(values.size());
            for (Object value : values) {
                if (ClassUtils.isAssignableValue(javaType, value)) {
                    parameters.add(value);
                } else if (value instanceof String reference) {
                    Object converted = PARAMETER_CONVERSIONS.convert(reference, javaType);
                    if (converted == null || !reference.equals(PARAMETER_CONVERSIONS.convert(converted, String.class))) {
                        throw new IllegalArgumentException("Grouped isolation mapping changes reference: " + property);
                    }
                    parameters.add(converted);
                } else {
                    throw new IllegalArgumentException("Grouped isolation value type does not match property: " + property);
                }
            }
            return match(context.qualifier(), parameters);
        }

        private Condition match(String qualifier, List<?> values) {
            if (values.isEmpty()) {
                return Condition.of("1 = 0");
            }
            String qualified = qualifier + "." + column;
            String sql = values.size() == 1 ? qualified + " = ?"
                    : qualified + " IN (" + String.join(", ", Collections.nCopies(values.size(), "?")) + ")";
            if (handler == null) {
                return new Condition(sql, values);
            }
            return new Condition(sql, values.stream().map(value -> new Condition.TypedValue(value, javaType, handler, jdbcType)).toList());
        }
    }

    private static void validateValueCount(String property, List<?> values) {
        if (values.size() > MAX_IN_VALUES) {
            throw new IllegalArgumentException("Isolation IN clause exceeds maximum parameter limit (" + MAX_IN_VALUES + "): " + property);
        }
    }

    static Condition combine(List<Condition> conditions, String delimiter, String emptySql) {
        if (conditions.isEmpty()) {
            return Condition.of(emptySql);
        }
        StringJoiner sql = new StringJoiner(delimiter, "(", ")");
        List<Object> parameters = new ArrayList<>();
        for (Condition condition : conditions) {
            sql.add("(" + condition.sql() + ")");
            parameters.addAll(condition.values());
        }
        return new Condition(sql.toString(), parameters);
    }
}
