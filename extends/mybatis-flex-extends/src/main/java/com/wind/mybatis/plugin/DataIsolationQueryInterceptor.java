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
 * 在 MyBatis Executor 执行 SELECT 前，依据当前工厂登记的 BaseMapper 实体为查询绑定读取范围。
 *
 * <p>只执行显式传入的策略，按优先级升序求值，同值保持输入顺序。策略内保留 OR 分组，
 * 各策略条件、本次附加条件和原筛选条件取 AND。空条件列表表示本策略不追加限制，空授权范围须返回恒假条件。
 *
 * <p>实例可并发复用，按工厂缓存元数据和改写计划。策略须线程安全，每次查询独立求值，
 * 先固定已检查的 SQL 和绑定参数，再生成或更新缓存键。
 *
 * <p>不裁决业务授权，不拦截写操作。受控查询限于单表、派生包装、UNION 和限定的正向 WHERE EXISTS，
 * 超出支持范围或结果映射包含嵌套查询时拒绝执行。
 *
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
     * 使用普通模式，对未匹配策略的实体仍执行本次附加条件。
     *
     * @param strategies 非空的隔离策略集合
     * @throws IllegalArgumentException 策略集合为空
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
     * 严格模式要求每个已登记实体匹配策略或明确声明为公共实体，未知物理表拒绝查询。
     * 公共声明不能覆盖适用策略，所有声明仍须在实际工厂登记 BaseMapper。
     *
     * @param strategies 完整策略集合
     * @param publicEntities 明确无需隔离的实体，不接受表名或请求输入
     * @return 严格覆盖的查询拦截器
     * @throws IllegalArgumentException 策略集合为空
     */
    public static DataIsolationQueryInterceptor strict(List<? extends DataIsolationStrategy> strategies,
                                                       Set<Class<?>> publicEntities) {
        return new DataIsolationQueryInterceptor(strategies, true, publicEntities);
    }

    /**
     * 为最终 Flex 查询累加可信条件，作用于精确匹配实体的每个物理表叶查询，不作用于关系内表。
     * 条件构造函数按实际别名生成参数化谓词，不接收外部 SQL，不执行 I/O。
     *
     * <p>参数须为 QueryWrapper 或通过 FlexConsts.QUERY 传递，允许 Flex 计数的单一 FROM 派生包装。
     * 附在其他参数或子查询上、目标实体缺失、构造失败或返回 null 时均拒绝查询。
     *
     * @param wrapper 保留附加条件的本次查询对象，不跨请求复用可变授权闭包
     * @param entityType 已在实际 SqlSessionFactory 登记的精确实体类型
     * @param condition 可信条件构造函数
     * @return 同一个查询对象
     */
    @NullMarked
    public static QueryWrapper addCondition(QueryWrapper wrapper, Class<?> entityType,
                                             Function<QueryContext, Condition> condition) {
        return FlexQueryIsolationConditions.addCondition(wrapper, entityType, condition);
    }

    /**
     * 在工厂完成 Mapper 登记后预热元数据，校验安装状态及必须受保护的实体，不读取请求范围。
     * requiredEntities 可从应用已有资源登记提取。策略自身的业务边界仍由应用校验。
     *
     * @param configuration 实际业务工厂配置
     * @param requiredEntities 必须有实体映射且匹配隔离策略的实体
     * @throws IllegalStateException 工厂未安装本拦截器或实体缺少策略覆盖
     */
    public void validate(Configuration configuration, Class<?>... requiredEntities) {
        validateInstallation(configuration);
        rewriterFor(configuration).validateRequiredEntities(requiredEntities);
    }

    /**
     * 校验当前工厂安装了本拦截器，且指定策略实例静态覆盖全部必需实体。不会读取请求范围或分组。
     *
     * @param configuration 实际业务工厂配置
     * @param requiredStrategy 必须在本拦截器中登记的策略实例
     * @param requiredEntities 必须已登记 BaseMapper 且由指定策略保护的实体
     * @throws IllegalStateException 安装、登记或策略覆盖不完整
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
