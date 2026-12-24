package com.wind.mybatis.isolation;

import com.wind.integration.core.enums.DataIsolationDimensions;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.TypeHandler;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.core.Ordered;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 为已登记实体的每个物理表查询提供参数化读取条件，分别处理根查询与策略生成的关系内表。
 *
 * <p>同一查询上的所有策略及其返回的条件都取 AND。策略内的并集须显式表达为 OR。
 * 空授权范围应返回恒假条件，空条件列表表示本策略不再限制。无法确定范围时须抛出异常。
 *
 * <p>策略实例可由并发查询共享，配置应不可变。静态匹配和映射签名只依赖实体元数据，
 * 请求范围在每次调用 {@link #resolve} 或 {@link #resolveRelation} 时读取。
 *
 * <p>策略只构造可信谓词。SQL 改写和参数绑定由拦截器执行，业务授权与写入校验由调用方负责。
 *
 * @author wuxp
 * @since 2026-10-30
 */
@NullMarked
public interface DataIsolationStrategy extends Ordered {

    /**
     * 仅依据实体元数据判断适用性，不读取请求上下文；结果用于元数据缓存与 SQL 支持边界检查。
     */
    boolean supports(EntityMetadata entity);

    /**
     * 同一物理表的多份实体映射须有相同的静态隔离语义。默认按完整实体元数据区分，
     * 策略确认可共享映射时才返回等价签名，不读取请求范围。
     */
    default Object mappingSignature(EntityMetadata entity) {
        return entity;
    }

    /**
     * 为当前物理表叶查询提供条件；UNION 的各分支分别求值，供应者应读取同一请求范围快照。
     * 空列表表示本策略不追加条件，异常表示拒绝执行。
     * 仅返回可信代码构造的谓词；值使用占位符绑定，不能修改原 SQL 或参数。
     */
    List<Condition> resolve(QueryContext context);

    /**
     * 为策略生成的 EXISTS 内表提供关系事实约束；不会用于原始业务 SQL 的子查询。
     * 所有适用策略都须明确声明关系语义，返回的标量条件取 AND，不能再次包含子查询。
     * 空列表表示本策略在关系场景不追加条件；不支持时拒绝，不能默认绕过根查询约束。
     *
     * @param context 关系内表及其独立别名
     * @return 当前关系事实所需的标量条件
     * @throws IllegalStateException 策略未声明关系场景的处理方式
     */
    default List<Condition> resolveRelation(QueryContext context) {
        throw new IllegalStateException("Isolation strategy does not support relation queries: "
                + getClass().getName() + ", entity=" + context.entity().type().getName()
                + ", statement=" + context.statementId());
    }

    @Override
    default int getOrder() {
        return 0;
    }

    /**
     * 实体字段的读取范围。property 是 Java 持久化属性名，物理列由实体元数据解析。
     * dimension 是可选的内置维度标签；组合方式和是否允许忽略由消费策略决定。
     *
     * @param entityType    适用实体或接口类型
     * @param property      Java 持久化属性名
     * @param scopeSupplier 当前查询的允许值范围
     * @param dimension     可选的内置维度标签
     * @author wuxp
     * @since 2026-10-30
     */
    record FieldRule(Class<?> entityType, String property, Supplier<@Nullable DataIsolationScope> scopeSupplier,
                     @Nullable DataIsolationDimensions dimension) {

        public FieldRule {
            IsolationPropertyBinder.validateProperty(property);
            if (dimension != null && !dimension.isolationType().isAssignableFrom(entityType)) {
                throw new IllegalArgumentException("Isolation entity must implement " + dimension.isolationType().getName());
            }
        }

        public FieldRule(Class<?> entityType, String property, Supplier<@Nullable DataIsolationScope> scopeSupplier) {
            this(entityType, property, scopeSupplier, null);
        }

        public static FieldRule forDimension(DataIsolationDimensions dimension, String property,
                                             Supplier<@Nullable DataIsolationScope> scopeSupplier) {
            return new FieldRule(dimension.isolationType(), property, scopeSupplier, dimension);
        }
    }

    /**
     * 当前工厂登记的实体与 Java 属性到物理列的映射。
     *
     * @param type            实体类型
     * @param propertyColumns Java 属性到物理列的映射
     * @author wuxp
     * @since 2026-10-30
     */
    record EntityMetadata(Class<?> type, Map<String, String> propertyColumns) {
        public EntityMetadata {
            propertyColumns = Map.copyOf(propertyColumns);
        }
    }

    /**
     * 当前单表叶查询目标；派生包装及 UNION 各分支使用自己的实体和别名，不承诺任意关联查询。
     *
     * @param statementId MyBatis 语句标识
     * @param tableName   查询的物理表名
     * @param qualifier   当前表别名或限定表名
     * @param entity      实体元数据
     * @author wuxp
     * @since 2026-10-30
     */
    record QueryContext(String statementId, String tableName, String qualifier, EntityMetadata entity) {
        public String column(String property) {
            return qualifier + "." + IsolationPropertyBinder.column(entity, property);
        }
    }

    /**
     * 参数化谓词及按占位符顺序排列的值。普通参数按运行时 Java 类型绑定，允许 null。
     * 需要指定处理器时使用 {@link TypedValue}，原查询参数的 JDBC 类型和处理器保持不变。
     *
     * @param sql    参数化 SQL 谓词
     * @param values 按占位符顺序排列的参数值
     * @author wuxp
     * @since 2026-10-30
     */
    record Condition(String sql, List<?> values) {
        public Condition {
            if (sql.isBlank()) {
                throw new IllegalArgumentException("Isolation condition must not be blank");
            }
            values = Collections.unmodifiableList(new ArrayList<>(values));
        }

        public static Condition of(String sql, Object... values) {
            return new Condition(sql, Arrays.asList(values));
        }

        /**
         * 保留单个占位符的显式类型信息。绑定时优先复用当前 MyBatis 配置登记的处理器实例。
         *
         * @param value       实际绑定值，可为 null
         * @param javaType    参数声明的 Java 类型
         * @param typeHandler 处理该参数的类型处理器
         * @param jdbcType    显式 JDBC 类型，未指定时为 null
         * @author wuxp
         * @since 2026-12-24
         */
        public record TypedValue(@Nullable Object value, Class<?> javaType, Class<? extends TypeHandler<?>> typeHandler,
                                 @Nullable JdbcType jdbcType) {
        }

        /**
         * 合并可信条件，保留左右分组及参数顺序，不省略任一条件的校验。
         */
        public Condition and(Condition other) {
            return combine(other, "AND");
        }

        /**
         * 合并可信条件的并集；原查询与其他隔离边界仍独立成立。
         */
        public Condition or(Condition other) {
            return combine(other, "OR");
        }

        /**
         * 对是否命中取反：原条件为 FALSE 或 SQL UNKNOWN 时均返回 TRUE。
         * 用于排除匹配集合；不能用普通 NOT 将字段无值误判为命中限制。
         */
        public Condition not() {
            return new Condition("(" + sql + ") IS NOT TRUE", values);
        }

        private Condition combine(Condition other, String operator) {
            List<Object> parameters = new ArrayList<>(values);
            parameters.addAll(other.values());
            return new Condition("(" + sql + ") " + operator + " (" + other.sql() + ")", parameters);
        }
    }
}
