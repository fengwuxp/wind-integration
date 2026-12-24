package com.wind.mybatis.plugin;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.mybatisflex.core.query.QueryWrapper;
import com.wind.mybatis.isolation.DataIsolationStrategy;
import com.wind.mybatis.isolation.DataIsolationStrategy.Condition;
import com.wind.mybatis.isolation.DataIsolationStrategy.QueryContext;
import com.wind.mybatis.plugin.IsolationSqlDiagnostics.PreparationStage;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.cache.CacheKey;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ResultMap;
import org.apache.ibatis.mapping.ResultMapping;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;
import org.jspecify.annotations.NullMarked;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * 在 MyBatis {@link Executor} 执行 {@code SELECT} 前，将当前请求的行级读取范围写入查询条件。
 * 拦截四参数和六参数 {@code query} 以及 {@code queryCursor}。功能授权、写入时的字段填充、
 * 修改或删除前的对象权限检查由业务侧负责，本插件不拦截 {@code INSERT}、{@code UPDATE} 或 {@code DELETE}。
 *
 * <p>选择模式时，先确定目标 {@code SqlSessionFactory} 是否要求所有实体都明确声明隔离方式。
 * <ul>
 *     <li>普通模式用 {@code new DataIsolationQueryInterceptor(strategies)}，适合逐步接入或混合数据源。
 *     查询通过通用检查后，若整条 SQL 既未命中策略，也没有 {@link #addCondition addCondition} 附加条件，则保留原 SQL。
 *     未登记表或未匹配策略的表不会自动获得保护。</li>
 *     <li>需要逐表确认覆盖时，用严格模式 {@link #strict(List, Set) strict(strategies, publicEntities)}。
 *     每个已登记实体必须匹配策略或列入 {@code publicEntities}，两者互斥。
 *     引用未登记的物理表或带 Schema 前缀的表名时拒绝查询。</li>
 * </ul>
 *
 * <p>沿用 {@link com.wind.mybatis.isolation.FieldDataIsolationStrategy} 示例中的工作空间规则和订单分组。
 * 在工厂投入使用前注册插件，全部 Mapper 就绪后再做启动校验。
 * <pre>{@code
 * var baseStrategy = FieldDataIsolationStrategy.withDefaults(List.of(workspaces));
 * var rbacStrategy = FieldDataIsolationStrategy.grouped(List.of(orders)).withOrder(10);
 * var interceptor = new DataIsolationQueryInterceptor(List.of(baseStrategy, rbacStrategy));
 * var configuration = sqlSessionFactory.getConfiguration();
 * configuration.addInterceptor(interceptor);
 *
 * // 在 SmartInitializingSingleton 回调中验证分组策略，防止只注册了基础策略。
 * interceptor.validate(configuration, rbacStrategy, OrderEntity.class);
 * }</pre>
 *
 * <p>查询时可进一步限定订单主键。使用同一工厂的 Mapper，计数只反映本次可见的订单数。
 * <pre>{@code
 * var selected = FieldCondition.ofValues("id", allowedOrderIds);
 * var query = DataIsolationQueryInterceptor.addCondition(
 *         QueryWrapper.create(), OrderEntity.class, selected::toCondition);
 * long visibleCount = orderMapper.selectCountByQuery(query);
 * }</pre>
 *
 * <p>每次查询按以下顺序准备，任一步失败都会中止查询。
 * <ol>
 *     <li>检查 {@link ResultMap}，拒绝带 {@code nestedQueryId} 的嵌套查询，包括 {@code <association>} 和
 *     {@code <collection>} 的即时或懒加载。再按当前 {@link Configuration} 注册的 MyBatis-Flex {@code BaseMapper}
 *     元数据识别实际读取物理表的叶查询。</li>
 *     <li>每个叶查询按 {@link DataIsolationStrategy#getOrder()} 升序求值，同序保持注册顺序。
 *     原 {@code WHERE}、所有适用策略的条件和本次附加条件取 {@code AND}，值通过 {@code ?} 绑定。
 *     策略返回空列表表示不追加条件，拒绝所有行须返回 {@code 1 = 0}。</li>
 *     <li>复制 {@link MappedStatement} 并固定已检查的 {@link BoundSql}，防止下游插件重读 {@code SqlSource} 时得到另一条 SQL。
 *     六参数 {@code query} 替换 {@code BoundSql} 时同步重算传入的 {@link CacheKey}，确保二级缓存能区分不同读取范围。</li>
 * </ol>
 *
 * <p>受控查询支持单表、带别名的 {@code FROM (SELECT ...)} 派生表（如分页计数）以及
 * {@code UNION [ALL | DISTINCT]}。各分支的物理表都须登记，逐个分支独立求值。
 * 受控主查询拒绝 {@code JOIN}、{@code WITH}（CTE）和不受支持的子查询。
 * 尾随第二条语句、跨方言有歧义的注释或转义字面量也会被拒绝，失败时不会退回原 SQL 执行。
 *
 * <p>业务 SQL 的 {@code WHERE EXISTS (SELECT 1 ...)} 只允许出现在保持正向语义的布尔分支上，
 * 例如直接用 {@code AND} 或 {@code OR} 连接，不能取反或藏在函数中。内表须已登记、无隔离策略且不带 Schema，
 * 内部至多允许一次受限的 {@code INNER JOIN ... ON}。策略生成的关系条件另按 {@link DataIsolationStrategy#resolveRelation} 处理。
 *
 * <p>策略和回调支持并发时，同一拦截器可跨线程和工厂复用。工厂元数据按 {@code Configuration} 弱键缓存，
 * 最多保留 32 份，缓存键不阻碍配置回收。单表改写计划按 SQL 字符数和参数索引等估算权重并限制总量，闲置 30 分钟过期。
 * 两者都不缓存授权结果。涉及实时撤权、转派或任职到期时，建议配置 {@code localCacheScope=STATEMENT}
 * 并关闭 MyBatis 二级缓存，避免复用旧查询结果。
 *
 * <p>正常查询不写 {@code INFO} 日志。准备阶段拒绝查询时，{@code WARN} 记录阶段、异常类型和 {@code causeType}，
 * 不记录 SQL 原文或参数。排障时可在单个实例上临时开启 {@code DEBUG} 查看准备耗时和 {@code sqlChanged}，
 * 或用 {@code TRACE} 对比改写前后的结构。字面量替换为 {@code <literal>}，无法安全展示时省略 SQL。
 *
 * @see DataIsolationStrategy
 * @see com.wind.mybatis.isolation.FieldDataIsolationStrategy
 * @author wuxp
 * @since 2026-10-16
 */
@Slf4j
@Intercepts({
        @Signature(type = Executor.class, method = "query", args = {
                MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class
        }),
        @Signature(type = Executor.class, method = "query", args = {
                MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class, CacheKey.class, BoundSql.class
        }),
        @Signature(type = Executor.class, method = "queryCursor", args = {
                MappedStatement.class, Object.class, RowBounds.class
        })
})
public final class DataIsolationQueryInterceptor implements Interceptor {

    private static final int MAX_CACHED_CONFIGURATIONS = 32;

    private final List<DataIsolationStrategy> strategies;

    private final boolean strict;

    private final Set<Class<?>> publicEntities;

    private final Cache<Configuration, SelectIsolationRewriter> rewriters = Caffeine.newBuilder()
            .weakKeys()
            .maximumSize(MAX_CACHED_CONFIGURATIONS)
            .build();

    /**
     * 创建普通模式拦截器。已登记实体即使没有匹配策略，也能通过 {@link #addCondition} 限定本次查询。
     * 需要发现漏配策略或未登记表时使用 {@link #strict(List, Set)}。
     *
     * @param strategies 全部读取策略，按求值顺序升序排列，同序保持列表顺序
     * @throws IllegalArgumentException 策略列表为空
     */
    public DataIsolationQueryInterceptor(List<? extends DataIsolationStrategy> strategies) {
        this(strategies, false, Set.of());
    }

    private DataIsolationQueryInterceptor(List<? extends DataIsolationStrategy> strategies, boolean strict,
                                          Set<Class<?>> publicEntities) {
        if (strategies.isEmpty()) {
            throw new IllegalArgumentException("Isolation strategies must not be empty");
        }
        List<DataIsolationStrategy> ordered = new ArrayList<>(List.copyOf(strategies));
        ordered.sort(Comparator.comparingInt(DataIsolationStrategy::getOrder));
        this.strategies = List.copyOf(ordered);
        this.strict = strict;
        this.publicEntities = Set.copyOf(publicEntities);
    }

    /**
     * 创建要求逐个实体明确隔离方式的拦截器。公共实体也须登记 {@code BaseMapper}，且不能同时匹配策略。
     * 单次附加条件不能代替策略登记。
     *
     * <p>创建时只保存配置。调用 {@link #validate(Configuration, Class[]) validate} 或首次查询时才检查工厂映射和策略覆盖。
     * 若多个工厂的公共实体清单不同，应分别创建拦截器。
     *
     * @param strategies     适用于该工厂的全部读取策略
     * @param publicEntities 明确无需常驻隔离策略的实体类，没有公共实体时传空集合
     * @return 严格模式拦截器
     * @throws IllegalArgumentException 策略列表为空
     */
    public static DataIsolationQueryInterceptor strict(List<? extends DataIsolationStrategy> strategies,
                                                       Set<Class<?>> publicEntities) {
        return new DataIsolationQueryInterceptor(strategies, true, publicEntities);
    }

    /**
     * 在原 {@link QueryWrapper} 上追加一条可信条件，进一步缩小本次查询的可见范围。
     * 重复调用按 {@code AND} 累加，作用于所有精确匹配目标实体的根查询分支，不传入关系内表。
     *
     * <p>把条件加在最终根查询上，将查询对象直接作为 Mapper 参数或通过 {@code FlexConsts.QUERY} 绑定。
     * 分页计数生成的单一 {@code FROM} 派生包装会保留条件。
     * 若目标实体未出现在根查询中，或条件挂在非标准参数、{@code UNION} 子分支、
     * 投影、{@code WHERE}、{@code HAVING}、{@code JOIN}、{@code ON} 或 {@code WITH} 的子查询中，拦截器会在执行时拒绝查询。
     *
     * @param wrapper    本次查询对象，条件随对象保留，携带请求范围时不要跨请求复用
     * @param entityType 已在当前工厂登记 {@code BaseMapper} 的精确实体类
     * @param condition  按当前表别名构造参数化条件的可信回调，不得拼接外部 SQL、执行数据库查询或返回 {@code null}
     * @return 已追加条件的原查询对象
     * @throws IllegalArgumentException 查询对象中已有的附加条件数据格式无效
     */
    @NullMarked
    public static QueryWrapper addCondition(QueryWrapper wrapper, Class<?> entityType,
                                             Function<QueryContext, Condition> condition) {
        return FlexQueryIsolationConditions.addCondition(wrapper, entityType, condition);
    }

    /**
     * 全部 Mapper 登记后，检查当前工厂已安装本拦截器，并确认指定实体各自至少匹配一条策略。
     * 校验只读取静态映射，不调用请求级范围供应者。
     *
     * <p>例如，订单只匹配租户规则就能通过此项检查。若还必须应用 RBAC 分组策略，
     * 请用 {@link #validate(Configuration, DataIsolationStrategy, Class[])} 单独校验该策略。
     *
     * @param configuration    业务 Mapper 所属工厂的配置
     * @param requiredEntities 必须登记 {@code BaseMapper} 且至少匹配一条策略的实体类
     * @throws IllegalArgumentException 无法解析 Mapper 实体、字段绑定无效或同表实体的隔离映射冲突
     * @throws IllegalStateException 当前拦截器实例未安装、必需实体缺少策略覆盖或违反严格模式的登记要求
     */
    public void validate(Configuration configuration, Class<?>... requiredEntities) {
        validateInstallation(configuration);
        rewriterFor(configuration).validateRequiredEntities(requiredEntities);
    }

    /**
     * 在全部 Mapper 就绪后，检查本拦截器已安装，且指定策略实例已注册并覆盖每个必需实体。
     * 只检查静态匹配，不调用范围或分组供应者，也不判断某次请求能看到哪些行。
     *
     * <p>按引用相等（{@code ==}）核对策略。若用 {@code withOrder(10)} 调整了顺序，
     * 须传入注册时保存的返回值。原实例和再次调用生成的实例都不能替代它。
     *
     * @param configuration    业务 Mapper 所属工厂的配置
     * @param requiredStrategy 实际注册到本拦截器的策略实例
     * @param requiredEntities 必须登记 {@code BaseMapper} 且由该策略覆盖的实体类
     * @throws IllegalArgumentException 无法解析 Mapper 实体、字段绑定无效或同表实体的隔离映射冲突
     * @throws IllegalStateException 当前拦截器未安装、指定实例未注册、必需实体未被该实例覆盖或违反严格模式的登记要求
     */
    public void validate(Configuration configuration, DataIsolationStrategy requiredStrategy, Class<?>... requiredEntities) {
        validateInstallation(configuration);
        if (strategies.stream().noneMatch(strategy -> strategy == requiredStrategy)) {
            throw new IllegalStateException("Isolation interceptor has not registered the required strategy: "
                    + requiredStrategy.getClass().getName());
        }
        rewriterFor(configuration).validateRequiredEntities(requiredStrategy, requiredEntities);
    }

    private void validateInstallation(Configuration configuration) {
        if (configuration.getInterceptors().stream().noneMatch(interceptor -> interceptor == this)) {
            throw new IllegalStateException("SqlSessionFactory has not installed this isolation interceptor");
        }
    }

    /**
     * 为当前查询固定经过检查的 SQL 和参数，再交给后续插件与执行器。非 {@code SELECT} 调用直接转交。
     *
     * @param invocation 当前执行器调用
     * @return 后续调用返回的查询结果或游标
     * @throws IllegalArgumentException 实体映射、隔离条件或附加条件的绑定无效
     * @throws IllegalStateException 查询结构不受支持、严格模式覆盖不完整或必要的隔离范围缺失
     * @throws Throwable 策略求值或后续调用抛出的其他异常
     */
    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        Object[] args = invocation.getArgs();
        MappedStatement statement = (MappedStatement) args[0];
        if (statement.getSqlCommandType() != SqlCommandType.SELECT) {
            return invocation.proceed();
        }
        boolean debugEnabled = IsolationSqlDiagnostics.isDebugLoggingEnabled(log);
        long started = debugEnabled ? System.nanoTime() : 0;
        PreparationStage stage = PreparationStage.RESULT_MAPPING;
        BoundSql original;
        BoundSql isolated;
        try {
            rejectNestedQueries(statement, statement.getResultMaps(), new HashSet<>());
            stage = PreparationStage.BOUND_SQL;
            Object parameter = args[1];
            original = args.length == 6 ? (BoundSql) args[5] : statement.getBoundSql(parameter);
            stage = PreparationStage.METADATA;
            SelectIsolationRewriter rewriter = rewriterFor(statement.getConfiguration());
            stage = PreparationStage.REWRITE;
            isolated = rewriter.rewrite(statement, original);
            stage = PreparationStage.STATEMENT_COPY;
            // 下游插件可能重新读取 SqlSource，未改写的 SQL 也必须固定为已检查的版本。
            MappedStatement copy = copyStatement(statement, isolated);
            args[0] = copy;
            if (isolated != original) {
                Object isolatedParameter = isolated.getParameterObject();
                args[1] = isolatedParameter;
                if (args.length == 6) {
                    stage = PreparationStage.CACHE_KEY;
                    Executor executor = (Executor) invocation.getTarget();
                    RowBounds rowBounds = (RowBounds) args[2];
                    args[4] = executor.createCacheKey(copy, isolatedParameter, rowBounds, isolated);
                    args[5] = isolated;
                }
            }
        } catch (RuntimeException failure) {
            IsolationSqlDiagnostics.logRejectedQuery(log, statement, stage, failure);
            throw failure;
        }
        IsolationSqlDiagnostics.logPreparedQuery(log, statement, original, isolated, debugEnabled, started);
        return invocation.proceed();
    }

    private SelectIsolationRewriter rewriterFor(Configuration configuration) {
        int mapperCount = configuration.getMapperRegistry().getMappers().size();
        SelectIsolationRewriter current = rewriters.getIfPresent(configuration);
        if (current != null && current.mapperCount() == mapperCount) {
            return current;
        }
        return rewriters.asMap().compute(configuration, (key, previous) -> {
            int latestMapperCount = key.getMapperRegistry().getMappers().size();
            if (previous != null && previous.mapperCount() == latestMapperCount) {
                return previous;
            }
            return new SelectIsolationRewriter(key, strict, publicEntities, strategies.toArray(DataIsolationStrategy[]::new));
        });
    }

    private void rejectNestedQueries(MappedStatement statement, List<ResultMap> resultMaps, Set<String> visited) {
        for (ResultMap resultMap : resultMaps) {
            if (!visited.add(resultMap.getId())) {
                continue;
            }
            if (resultMap.getDiscriminator() != null) {
                for (String target : resultMap.getDiscriminator().getDiscriminatorMap().values()) {
                    rejectNestedQueries(statement, List.of(statement.getConfiguration().getResultMap(target)), visited);
                }
            }
            for (ResultMapping mapping : resultMap.getResultMappings()) {
                if (mapping.getNestedQueryId() != null) {
                    throw new IllegalStateException("Nested selects/lazy loading are not supported by read isolation: " + statement.getId());
                }
                if (mapping.getNestedResultMapId() != null) {
                    ResultMap nested = statement.getConfiguration().getResultMap(mapping.getNestedResultMapId());
                    rejectNestedQueries(statement, List.of(nested), visited);
                }
            }
        }
    }

    private MappedStatement copyStatement(MappedStatement source, BoundSql sql) {
        MappedStatement.Builder builder = new MappedStatement.Builder(source.getConfiguration(), source.getId(),
                ignored -> sql, source.getSqlCommandType())
                .resource(source.getResource())
                .fetchSize(source.getFetchSize())
                .timeout(source.getTimeout())
                .statementType(source.getStatementType())
                .resultSetType(source.getResultSetType())
                .parameterMap(source.getParameterMap())
                .resultMaps(source.getResultMaps())
                .cache(source.getCache())
                .flushCacheRequired(source.isFlushCacheRequired())
                .useCache(source.isUseCache())
                .resultOrdered(source.isResultOrdered())
                .keyGenerator(source.getKeyGenerator())
                .databaseId(source.getDatabaseId())
                .lang(source.getLang())
                .dirtySelect(source.isDirtySelect());
        if (source.getKeyProperties() != null) {
            builder.keyProperty(String.join(",", source.getKeyProperties()));
        }
        if (source.getKeyColumns() != null) {
            builder.keyColumn(String.join(",", source.getKeyColumns()));
        }
        if (source.getResultSets() != null) {
            builder.resultSets(String.join(",", source.getResultSets()));
        }
        return builder.build();
    }
}
