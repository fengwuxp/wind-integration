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
 * 按实体的 Java 持久化属性为 {@code SELECT} 构造参数化行过滤条件。
 * 原 SQL 的解析、改写和参数绑定由 {@link com.wind.mybatis.plugin.DataIsolationQueryInterceptor} 负责。
 * 功能授权、返回列裁剪和 {@code INSERT}、{@code UPDATE}、{@code DELETE} 的写入校验由调用方负责。
 *
 * <p>两类规则可以独立使用。同时配置时，一行数据必须满足全部基础字段限制，并命中至少一个完整的授权分组。
 * <ul>
 *     <li>基础字段规则 {@link FieldRule} 按实体类、父类或标记接口匹配，适合跨表的租户、工作空间等限制。
 *     各字段取 {@code AND}。同一内置维度只选最具体的适用规则。若剩下多个互不包含的接口，绑定时拒绝。</li>
 *     <li>实体分组规则 {@link EntityGroupRule} 只匹配登记的实体类，子类和映射到同一表的其他类都不共享分组。
 *     每条授权写成一个 {@link ConditionGroup}，组内取 {@code AND}，组间取 {@code OR}，避免把不同授权的字段交叉配对。</li>
 * </ul>
 * 策略生成的 {@code EXISTS} 关系内表只应用内表自身的基础字段规则，详见 {@link #resolveRelation(QueryContext)}。
 *
 * <p>例如，订单实体实现了工作空间隔离接口。先限定可见工作空间，再允许查看本人负责的订单，
 * 或管理范围内已分配负责人的订单。{@code access} 在回调执行时读取当前请求的授权快照。
 * <pre>{@code
 * var workspaces = FieldRule.forDimension(DataIsolationDimensions.WORKSPACE,
 *         "workspaceId", () -> DataIsolationScope.ofValues(access.workspaceIds()));
 * var baseStrategy = FieldDataIsolationStrategy.withDefaults(List.of(workspaces));
 *
 * var orders = new EntityGroupRule(OrderEntity.class, Set.of("workspaceId", "ownerId"), () -> {
 *     var mine = FieldCondition.ofValues("ownerId", List.of(access.userId()));
 *     var managed = FieldCondition.ofValues("workspaceId", access.managedWorkspaceIds());
 *     var assigned = FieldCondition.isNotNull("ownerId");
 *     return List.of(
 *             new ConditionGroup(List.of(mine), List.of()),
 *             new ConditionGroup(List.of(managed, assigned), List.of()));
 * });
 * var rbacStrategy = FieldDataIsolationStrategy.grouped(List.of(orders)).withOrder(10);
 * }</pre>
 * <p>将两条策略一起注册。{@link #withOrder(int)} 返回新实例，原实例不变。
 * 启动时调用 {@code validate(configuration, rbacStrategy, OrderEntity.class)} 须传入注册时的同一实例。
 *
 * <p>范围为空、显式放行和求值失败有不同后果。
 * <ul>
 *     <li>空值集合和分组供应者返回的空列表 {@code List.of()} 都编译为 {@code 1 = 0}，分别使该字段条件或整个分组并集恒假。</li>
 *     <li>{@link DataIsolationScope#UNRESTRICTED} 仅跳过当前维度。{@link ConditionGroup#unrestricted()} 使一个分支恒真，
 *     因而整个分组并集不再限行。其他分支的属性白名单和取值仍须通过校验，基础限制仍然有效。</li>
 *     <li>范围供应者、分组供应者或可信条件回调返回 {@code null} 或抛出异常时，查询立即中止。</li>
 * </ul>
 *
 * <p>配置时填写 Java 持久化属性名（如 {@code workspaceId}），属性名和映射列名都须是简单标识符。
 * 绑定时解析父类泛型字段的实际类型，拒绝使用 {@code AbstractEncryptBaseTypeHandler} 的加密列。
 * 单个字段的 {@code IN} 条件最多绑定 1000 个值。
 *
 * <p>策略配置不可变，只缓存静态属性绑定。{@code UNION} 各分支、分页计数和明细查询会分别调用供应者。
 * 共享策略时，供应者应能并发读取同一请求内稳定的快照，避免在回调中再次查询受同一规则约束的表。
 *
 * @see DataIsolationStrategy
 * @see DataIsolationScope
 * @author wuxp
 * @since 2026-10-30
 */
@NullMarked
public final class FieldDataIsolationStrategy implements DataIsolationStrategy {

    private final IsolationPropertyBinder binder;
    private final Map<Class<?>, EntityGroupRule> groupedRules;
    private final int order;

    private final Map<EntityMetadata, Map<FieldRule, PropertySpec>> entityBindings = new ConcurrentHashMap<>();

    /**
     * 只启用给定的基础字段规则。需要默认维度时使用 {@link #withDefaults(List)}。
     *
     * @param rules 按实体类型匹配的基础字段规则，空列表不约束任何实体
     * @throws IllegalArgumentException 同一类型重复声明同一维度或同一属性
     */
    public FieldDataIsolationStrategy(List<FieldRule> rules) {
        this(new IsolationPropertyBinder(List.of(), rules), Map.of(), 0);
    }

    private FieldDataIsolationStrategy(IsolationPropertyBinder binder, Map<Class<?>, EntityGroupRule> groupedRules, int order) {
        this.binder = binder;
        this.groupedRules = groupedRules;
        this.order = order;
    }

    /**
     * 为实现相应隔离接口的实体启用租户、工作空间、环境和测试数据四个默认维度。
     * 默认从 {@link DataIsolationContextHolder} 读取 {@code tenantId}、{@code workspaceId}、{@code env}
     * 和 {@code testData}。只有标明维度的规则响应 {@link DataIsolationQueryIgnoreHolder} 的临时忽略。
     *
     * <p>覆盖维度时，{@link FieldRule} 的目标类型必须实现对应的隔离接口。
     * 同一维度优先选用匹配的自定义规则，连同属性和范围供应者一起替换默认规则。
     * 未标明维度的普通字段始终作为附加限制，与已有规则取交集。
     *
     * @param overrides 维度覆盖规则和附加字段规则，传空列表保留全部默认规则
     * @return 启用默认维度并应用上述配置的策略
     * @throws IllegalArgumentException 自定义规则对同一类型重复声明同一维度或同一属性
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
     * 只对精确登记的实体应用分组规则。需要默认维度时，将此策略与 {@link #withDefaults(List)} 的结果一起注册。
     *
     * @param groupRules 每个实体至多一条规则，同一实体的多条授权由其供应者一次返回
     * @return 不含基础字段限制的分组策略
     * @throws IllegalArgumentException 同一实体类重复登记分组规则
     */
    public static FieldDataIsolationStrategy grouped(List<EntityGroupRule> groupRules) {
        return grouped(List.of(), groupRules);
    }

    /**
     * 将显式基础字段规则与分组规则组合在同一策略中，不自动添加默认维度。
     * 实体只匹配其中一类规则时，该类规则仍独立生效。
     *
     * @param baseRules  按实体类、父类或接口匹配的基础字段规则
     * @param groupRules 按精确实体类匹配的分组规则
     * @return 对命中的基础字段和分组并集取交集的策略
     * @throws IllegalArgumentException 同一类型重复声明维度、属性或分组规则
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
     * 保留当前配置并返回指定求值顺序的新策略，原实例不变。
     * 注册和启动校验须使用同一个返回值，重复调用即使顺序相同也会得到不同实例。
     *
     * @param order 数值越小越先求值，默认值为 0，顺序不影响策略间的 {@code AND} 关系
     * @return 具有指定顺序的新策略实例
     */
    public FieldDataIsolationStrategy withOrder(int order) {
        return new FieldDataIsolationStrategy(binder, groupedRules, order);
    }

    @Override
    public int getOrder() {
        return order;
    }

    /**
     * 静态绑定基础字段并校验分组属性白名单，不调用请求级供应者。
     *
     * @param entity 当前工厂的实体映射
     * @return 存在匹配的基础字段规则或精确登记的分组规则时返回 {@code true}
     * @throws IllegalArgumentException 维度规则存在歧义、属性映射无效或使用了加密列
     */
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

    /**
     * 为同表实体提供可比较的隔离签名。仅有基础规则时比较字段绑定，存在分组时保留实体身份。
     * 同一张表的签名不一致时，拦截器拒绝该映射，避免混用不同实体的授权分支。
     *
     * @param entity 待比较的实体映射
     * @return 有分组时为实体元数据，否则为基础规则及其属性绑定
     * @throws IllegalArgumentException 绑定基础字段时遇到维度歧义、无效映射或加密列
     */
    @Override
    public Object mappingSignature(EntityMetadata entity) {
        return groupedRules.containsKey(entity.type()) ? entity : boundFields(entity);
    }

    /**
     * 为当前物理表生成基础条件，再把该实体的分组并集作为一条附加条件。
     * 分组供应者返回空列表时追加 {@code 1 = 0}。若存在恒真分支，先校验全部分组，再省略恒真的并集。
     *
     * @param context 当前分支的实体映射和表别名
     * @return 需同时满足的条件，空列表表示本策略不追加限制
     * @throws IllegalArgumentException 规则绑定失败、分组字段未登记、取值不兼容或超过数量上限
     * @throws IllegalStateException 范围供应者、分组供应者或可信条件回调返回 {@code null}
     */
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

    /**
     * 为策略生成的 {@code EXISTS} 内表保留租户等基础限制，不调用内表的分组供应者。
     * 业务 SQL 自带的子查询由拦截器另行校验，不经过此入口。
     *
     * @param context 关系内表的实体映射和独立别名
     * @return 内表必须同时满足的基础字段条件，空列表表示无附加限制
     * @throws IllegalArgumentException 规则绑定失败、范围值与属性类型不符或超过数量上限
     * @throws IllegalStateException 基础字段的范围供应者返回 {@code null}
     */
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
     * 对一个持久化属性限定允许值，或要求该列有值。
     *
     * <p>基础字段的范围值必须与属性类型兼容。分组中的字符串引用还允许无损转换。
     * 例如，{@code "001"} 可以匹配字符串属性，但转为 {@code Long} 再转回字符串会变成 {@code "1"}，因此拒绝。
     * 字段声明了自定义类型处理器时，参数通过 {@link Condition.TypedValue} 保留绑定信息。加密列不能作为隔离属性。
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

        /**
         * 匹配给定值中的任意一个。编译时，单值生成 {@code = ?}，多值生成 {@code IN (?, ...)}，
         * 空列表生成 {@code 1 = 0}，只使所在分支失效。
         *
         * @param property Java 持久化属性名，如 {@code ownerId}
         * @param values   允许值列表，可为空。编译时最多接受 1000 个值
         * @return 保存取值快照的字段条件
         * @throws IllegalArgumentException 属性名不是简单标识符
         * @throws NullPointerException 列表或其中任一元素为 {@code null}
         */
        public static FieldCondition ofValues(String property, List<?> values) {
            return new FieldCondition(property, FieldMatch.VALUES, values);
        }

        /**
         * 要求属性对应的列满足 {@code IS NOT NULL}。例如，负责人有值只能说明已分配，不能证明负责人是当前用户。
         *
         * @param property Java 持久化属性名
         * @return 不限定具体取值的非空条件
         * @throws IllegalArgumentException 属性名不是简单标识符
         */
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
         * 使用当前表别名和列映射生成字段条件。直接调用不会检查分组属性白名单。
         * 分组授权应通过 {@link ConditionGroup#toCondition(QueryContext, Set)} 或 {@link ConditionGroup#anyOf} 编译。
         *
         * @param context 当前分支的实体映射和表别名
         * @return 使用实际物理列的条件及其绑定值
         * @throws IllegalArgumentException 属性映射无效、使用加密列、取值超过 1000 个、类型不兼容或转换后无法还原原文
         * @throws org.springframework.core.convert.ConversionException 字符串引用无法转换为目标类型或无法转回字符串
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
     * 表示一条完整授权。组内字段条件和可信回调生成的条件取 {@code AND}，同一属性重复出现时也必须同时满足。
     *
     * <p>没有获准分支时传 {@code List.of()}，{@link #anyOf} 返回 {@code 1 = 0}。
     * 只有明确允许整个分组范围时才使用 {@link #unrestricted()}，它等价于两个列表都为空的组。
     *
     * <p>可信回调可构造受控的关联 {@code EXISTS}。用 {@link QueryContext#column(String)} 引用当前表的列，
     * 外部值通过 {@code ?} 绑定。回调中不要拼接外部 SQL 或执行数据库查询。
     *
     * @param fields            受实体属性白名单约束的字段条件
     * @param trustedConditions 按当前查询上下文生成条件的可信回调，每个回调都须返回有效条件
     * @author wuxp
     * @since 2026-11-20
     */
    public record ConditionGroup(List<FieldCondition> fields, List<Function<QueryContext, Condition>> trustedConditions) {
        public ConditionGroup {
            fields = List.copyOf(fields);
            trustedConditions = List.copyOf(trustedConditions);
        }

        /**
         * 显式允许当前分支。该分支使分组并集恒真，基础字段规则和其他策略仍然生效。
         *
         * @return 编译为 {@code 1 = 1} 的空条件组
         */
        public static ConditionGroup unrestricted() {
            return new ConditionGroup(List.of(), List.of());
        }

        public boolean isUnrestricted() {
            return fields.isEmpty() && trustedConditions.isEmpty();
        }

        /**
         * 逐个校验并编译字段条件，再与可信回调的结果取交集。
         * 白名单只校验 {@link FieldCondition}，回调生成的 SQL 由提供者负责。
         *
         * @param context           当前分支的实体映射和表别名
         * @param allowedProperties 允许用于分组的 Java 属性名
         * @return 组内各条件的交集，空组返回 {@code 1 = 1}
         * @throws IllegalArgumentException 字段未列入白名单、映射无效或取值不符合字段约束
         * @throws IllegalStateException 可信条件回调返回 {@code null}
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
         * 按 {@code OR} 合并各条完整授权，保留组内的字段组合与参数顺序。
         * 即使已有 {@link #unrestricted()} 分支，也会继续校验其他分支并执行其可信回调。
         *
         * @param context           当前分支的实体映射和表别名
         * @param allowedProperties 所有分组共用的 Java 属性白名单
         * @param groups            当前实体获准的全部分支
         * @return 各分支的并集，没有分支时返回 {@code 1 = 0}
         * @throws IllegalArgumentException 任一分支使用未登记字段、无效映射或不符合字段约束的值
         * @throws IllegalStateException 任一可信条件回调返回 {@code null}
         */
        public static Condition anyOf(QueryContext context, Set<String> allowedProperties, List<ConditionGroup> groups) {
            List<Condition> branches = List.copyOf(groups).stream()
                    .map(group -> group.toCondition(context, allowedProperties)).toList();
            return IsolationPropertyBinder.combine(branches, " OR ", "1 = 0");
        }
    }

    /**
     * 为一个精确实体类型登记可用属性和当前授权分组的来源。
     *
     * <p>构造时检查属性名格式，绑定实体时校验白名单中每个属性的列映射和类型。
     * 只有在解析匹配的查询分支时才调用供应者，每个分支调用一次。分页计数与明细、{@code UNION} 各分支应读取同一份请求快照。
     *
     * @param entityType        精确匹配的实体类，不匹配子类或同表的其他实体
     * @param allowedProperties 可用于 {@link FieldCondition} 的 Java 持久化属性名
     * @param groupsSupplier    返回完整分组列表。空列表拒绝所有行，包含 {@link ConditionGroup#unrestricted()} 时解除分组限制，
     *                          返回 {@code null} 或抛出异常时中止查询
     * @author wuxp
     * @since 2026-11-20
     */
    public record EntityGroupRule(Class<?> entityType, Set<String> allowedProperties, Supplier<List<ConditionGroup>> groupsSupplier) {
        /**
         * 保存属性白名单快照，实体映射留到绑定时检查。
         *
         * @param entityType        适用的实体类
         * @param allowedProperties 允许用于分组的 Java 属性名
         * @param groupsSupplier    按请求提供完整授权分组的回调
         * @throws IllegalArgumentException 白名单中的属性名不是简单标识符
         */
        public EntityGroupRule {
            allowedProperties = Set.copyOf(allowedProperties);
            allowedProperties.forEach(IsolationPropertyBinder::validateProperty);
        }
    }
}
