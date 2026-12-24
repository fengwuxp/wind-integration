package com.wind.mybatis.isolation;

import com.wind.integration.core.context.DataIsolationContextHolder;
import com.wind.integration.core.context.DataIsolationQueryIgnoreHolder;
import com.wind.integration.core.enums.DataIsolationDimensions;
import com.wind.mybatis.isolation.IsolationPropertyBinder.PropertySpec;
import lombok.EqualsAndHashCode;
import org.jspecify.annotations.NullMarked;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 按实体持久属性生成行级读取条件。基础规则可匹配父类或接口，分组仅匹配登记的实体类型。
 *
 * <p>基础字段取交集，同一维度使用最具体的规则。每组内按 AND 组合，组间按 OR 组合，再与基础字段取交集。
 * 空值集或空分组列表不允许任何行，显式空组只解除分组限制。关系内表仅应用基础规则。
 *
 * <p>策略配置不可变，可跨线程复用。缓存只保存静态绑定，供应者须线程安全并为同一请求的各查询分支提供一致快照。
 *
 * <p>本策略不计算业务授权，不控制返回列，也不校验写入归属。
 *
 * @author wuxp
 * @since 2026-10-30
 */
@NullMarked
public final class FieldDataIsolationStrategy implements DataIsolationStrategy {

    private final IsolationPropertyBinder binder;
    private final Map<Class<?>, EntityGroupRule> groupedRules;
    private final int order;

    private final Map<EntityMetadata, Map<FieldRule, PropertySpec>> entityBindings = new ConcurrentHashMap<>();

    public FieldDataIsolationStrategy(List<FieldRule> rules) {
        this(new IsolationPropertyBinder(List.of(), rules), Map.of(), 0);
    }

    private FieldDataIsolationStrategy(IsolationPropertyBinder binder, Map<Class<?>, EntityGroupRule> groupedRules, int order) {
        this.binder = binder;
        this.groupedRules = groupedRules;
        this.order = order;
    }

    /**
     * 显式启用租户、工作空间、环境和测试数据四个内置维度。
     *
     * @param overrides 覆盖对应维度的规则及额外的普通字段约束
     * @return 启用默认维度的策略
     */
    public static FieldDataIsolationStrategy withDefaults(List<FieldRule> overrides) {
        List<FieldRule> defaults = List.of(
                FieldRule.forDimension(DataIsolationDimensions.TENANT, "tenantId", () -> DataIsolationScope.of(DataIsolationContextHolder.getTenantId())),
                FieldRule.forDimension(DataIsolationDimensions.WORKSPACE, "workspaceId", () -> DataIsolationScope.of(DataIsolationContextHolder.getWorkspaceId())),
                FieldRule.forDimension(DataIsolationDimensions.ENVIRONMENT, "env", () -> DataIsolationScope.of(DataIsolationContextHolder.getEnv())),
                FieldRule.forDimension(DataIsolationDimensions.TEST_DATA, "testData", () -> DataIsolationScope.of(DataIsolationContextHolder.isTestData())));
        return new FieldDataIsolationStrategy(new IsolationPropertyBinder(defaults, overrides), Map.of(), 0);
    }

    /**
     * 仅应用实体分组规则，不添加基础字段规则。
     *
     * @param groupRules 按实体精确匹配的分组规则
     * @return 仅应用分组约束的策略
     */
    public static FieldDataIsolationStrategy grouped(List<EntityGroupRule> groupRules) {
        return grouped(List.of(), groupRules);
    }

    /**
     * 显式组合基础字段与完整分组，不隐式添加内置维度。
     *
     * @param baseRules 独立基础字段规则
     * @param groupRules 按实体精确匹配的分组规则
     * @return 同时应用基础字段与分组约束的策略
     */
    public static FieldDataIsolationStrategy grouped(List<FieldRule> baseRules, List<EntityGroupRule> groupRules) {
        IsolationPropertyBinder binder = new IsolationPropertyBinder(List.of(), baseRules);
        Map<Class<?>, EntityGroupRule> grouped = new LinkedHashMap<>();
        for (EntityGroupRule groupRule : groupRules) {
            if (grouped.putIfAbsent(groupRule.entityType(), groupRule) != null) {
                throw new IllegalArgumentException("Duplicate grouped isolation entity: " + groupRule.entityType().getName());
            }
        }
        return new FieldDataIsolationStrategy(binder, Map.copyOf(grouped), 0);
    }

    /**
     * 复制策略并指定执行顺序。
     *
     * @param order 执行顺序，仅影响求值先后
     * @return 保留全部规则的新策略，原策略不变
     */
    public FieldDataIsolationStrategy withOrder(int order) {
        return new FieldDataIsolationStrategy(binder, groupedRules, order);
    }

    @Override
    public int getOrder() {
        return order;
    }

    @Override
    public boolean supports(EntityMetadata entity) {
        return !boundFields(entity).isEmpty() || groupedRules.containsKey(entity.type());
    }

    private Map<FieldRule, PropertySpec> boundFields(EntityMetadata entity) {
        return entityBindings.computeIfAbsent(entity, key -> {
            EntityGroupRule groupRule = groupedRules.get(key.type());
            return binder.bind(key, groupRule == null ? Set.of() : groupRule.allowedProperties());
        });
    }

    @Override
    public Object mappingSignature(EntityMetadata entity) {
        // 分组按精确实体登记，同表不同实体不能直接复用分组。
        return groupedRules.containsKey(entity.type()) ? entity : boundFields(entity);
    }

    @Override
    public List<Condition> resolve(QueryContext context) {
        List<Condition> result = resolveBaseFields(context);
        EntityGroupRule groupRule = groupedRules.get(context.entity().type());
        if (groupRule != null) {
            List<ConditionGroup> supplied = groupRule.groupsSupplier().get();
            if (supplied == null) {
                throw new IllegalStateException("Missing isolation groups: " + groupRule.entityType().getName());
            }
            List<ConditionGroup> snapshot = List.copyOf(supplied);
            Condition compiled = ConditionGroup.anyOf(context, groupRule.allowedProperties(), snapshot);
            // 空组使整个并集恒真，但不能掩盖同级分组的配置或取值错误。
            if (snapshot.stream().noneMatch(ConditionGroup::isUnrestricted)) {
                result.add(compiled);
            }
        }
        return List.copyOf(result);
    }

    @Override
    public List<Condition> resolveRelation(QueryContext context) {
        return List.copyOf(resolveBaseFields(context));
    }

    private List<Condition> resolveBaseFields(QueryContext context) {
        List<Condition> result = new ArrayList<>();
        for (Map.Entry<FieldRule, PropertySpec> binding : boundFields(context.entity()).entrySet()) {
            FieldRule rule = binding.getKey();
            if (rule.dimension() != null && DataIsolationQueryIgnoreHolder.isIgnored(rule.dimension())) {
                continue;
            }
            DataIsolationScope scope = rule.scopeSupplier().get();
            if (scope == null) {
                throw new IllegalStateException("Missing isolation scope: " + rule.entityType().getName() + "." + rule.property());
            }
            if (scope.unrestricted()) {
                continue;
            }
            result.add(binding.getValue().matchScope(context, rule.property(), scope.values()));
        }
        return result;
    }

    /**
     * 一条持久属性约束。空集合不匹配任何行，字段非空须显式选择。
     *
     * @author wuxp
     * @since 2026-11-20
     */
    @NullMarked
    @EqualsAndHashCode
    public static final class FieldCondition {

        private enum FieldMatch {
            VALUES, IS_NOT_NULL
        }

        private final String property;
        private final FieldMatch match;
        private final List<?> values;

        private FieldCondition(String property, FieldMatch match, List<?> values) {
            IsolationPropertyBinder.validateProperty(property);
            this.property = property;
            this.match = match;
            this.values = List.copyOf(values);
        }

        public static FieldCondition ofValues(String property, List<?> values) {
            return new FieldCondition(property, FieldMatch.VALUES, values);
        }

        public static FieldCondition isNotNull(String property) {
            return new FieldCondition(property, FieldMatch.IS_NOT_NULL, List.of());
        }

        public String property() {
            return property;
        }

        public List<?> values() {
            return values;
        }

        /**
         * @param context 当前实体及查询别名，调用方负责限定允许使用的属性
         * @return 按持久属性绑定的条件，字符串转为字段类型后须能无损往返
         */
        public Condition toCondition(QueryContext context) {
            PropertySpec spec = IsolationPropertyBinder.propertySpec(context.entity(), property);
            if (match == FieldMatch.IS_NOT_NULL) {
                return Condition.of(context.qualifier() + "." + spec.column() + " IS NOT NULL");
            }
            return spec.matchReferences(context, property, values);
        }

        @Override
        public String toString() {
            return "FieldCondition[property=" + property + ", match=" + match + ", valueCount=" + values.size() + "]";
        }
    }

    /**
     * 一条完整 AND 分支，字段与可信条件均须成立；显式空组为真，不等于没有分组。
     * 关系函数必须保留同一关系行上的完整约束与真实外内关联，不执行 I/O。
     *
     * @param fields 字段条件，可重复相同属性以保留交集
     * @param trustedConditions 可信参数化条件，按当前查询别名构造，不能返回 null
     * @author wuxp
     * @since 2026-11-20
     */
    public record ConditionGroup(List<FieldCondition> fields, List<Function<QueryContext, Condition>> trustedConditions) {
        public ConditionGroup {
            fields = List.copyOf(fields);
            trustedConditions = List.copyOf(trustedConditions);
        }

        public static ConditionGroup unrestricted() {
            return new ConditionGroup(List.of(), List.of());
        }

        public boolean isUnrestricted() {
            return fields.isEmpty() && trustedConditions.isEmpty();
        }

        /**
         * @param context 当前实体及查询别名
         * @param allowedProperties 已登记的属性白名单
         * @return 单组内的交集，空组恒真
         */
        public Condition toCondition(QueryContext context, Set<String> allowedProperties) {
            List<Condition> conditions = new ArrayList<>();
            for (FieldCondition field : fields) {
                if (!allowedProperties.contains(field.property())) {
                    throw new IllegalArgumentException("Isolation group property is not registered: " + field.property());
                }
                conditions.add(field.toCondition(context));
            }
            for (Function<QueryContext, Condition> factory : trustedConditions) {
                Condition condition = factory.apply(context);
                if (condition == null) {
                    throw new IllegalStateException("Missing trusted isolation condition");
                }
                conditions.add(condition);
            }
            return IsolationPropertyBinder.combine(conditions, " AND ", "1 = 1");
        }

        /**
         * 按传入顺序校验全部分组，恒真分支也不跳过其余分组。
         *
         * @param context 当前实体及查询别名
         * @param allowedProperties 已登记的属性白名单
         * @param groups 完整的 AND 分组列表
         * @return 各组的并集，空列表恒假
         */
        public static Condition anyOf(QueryContext context, Set<String> allowedProperties, List<ConditionGroup> groups) {
            List<Condition> branches = List.copyOf(groups).stream()
                    .map(group -> group.toCondition(context, allowedProperties)).toList();
            return IsolationPropertyBinder.combine(branches, " OR ", "1 = 0");
        }
    }

    /**
     * 按实体类型精确匹配分组规则。策略只缓存静态属性绑定，每个 SQL 叶调用一次 {@code groupsSupplier}。
     * 同一请求的多个查询分支应读取同一份已准备好的分组快照。
     *
     * @param entityType 精确匹配的实体类型
     * @param allowedProperties 字段条件和可信条件可使用的根属性白名单
     * @param groupsSupplier 提供当前查询的完整 OR 分组，空列表为假，返回 null 或抛出异常表示来源失败
     * @author wuxp
     * @since 2026-11-20
     */
    public record EntityGroupRule(Class<?> entityType, Set<String> allowedProperties, Supplier<List<ConditionGroup>> groupsSupplier) {
        public EntityGroupRule {
            allowedProperties = Set.copyOf(allowedProperties);
            allowedProperties.forEach(IsolationPropertyBinder::validateProperty);
        }
    }
}
