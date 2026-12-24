package com.wind.mybatis.plugin;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.mybatisflex.core.BaseMapper;
import com.mybatisflex.core.table.TableInfo;
import com.mybatisflex.core.table.TableInfoFactory;
import com.wind.common.WindConstants;
import com.wind.mybatis.flex.MybatisFlexReadParameters;
import com.wind.mybatis.isolation.DataIsolationStrategy;
import com.wind.mybatis.isolation.DataIsolationStrategy.Condition;
import com.wind.mybatis.isolation.DataIsolationStrategy.Condition.TypedValue;
import com.wind.mybatis.isolation.DataIsolationStrategy.EntityMetadata;
import com.wind.mybatis.isolation.DataIsolationStrategy.QueryContext;
import lombok.extern.slf4j.Slf4j;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.JdbcNamedParameter;
import net.sf.jsqlparser.expression.JdbcParameter;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.ExistsExpression;
import net.sf.jsqlparser.expression.operators.relational.IsBooleanExpression;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.parser.CCJSqlParser;
import net.sf.jsqlparser.parser.CCJSqlParserConstants;
import net.sf.jsqlparser.parser.CCJSqlParserTreeConstants;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.parser.Node;
import net.sf.jsqlparser.parser.Token;
import net.sf.jsqlparser.parser.TokenMgrException;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.ParenthesedFromItem;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.TableStatement;
import net.sf.jsqlparser.statement.select.UnionOp;
import net.sf.jsqlparser.util.deparser.ExpressionDeParser;
import net.sf.jsqlparser.util.deparser.SelectDeParser;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.type.TypeHandler;
import org.apache.ibatis.type.TypeHandlerRegistry;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import static net.sf.jsqlparser.parser.CCJSqlParserConstants.K_TABLE;

/**
 * 对受支持查询的物理表叶节点追加隔离，保留原参数身份并按最终 SQL 顺序重新绑定。
 *
 * @author wuxp
 * @since 2026-10-16
 */
@Slf4j
final class SelectIsolationRewriter {

    private static final Set<String> UNION_MODIFIERS = Set.of("", "ALL", "DISTINCT");

    private static final String THREAD_NAME_PREFIX = "wind-isolation-parser-";

    private static final long MAX_PLAN_CACHE_WEIGHT = 1024 * 1024L;

    private static final Duration PLAN_IDLE_TTL = Duration.ofMinutes(30);

    private static final ExecutorService PARSER_EXECUTOR = createParserExecutor();

    private final ExecutorService parserExecutor;

    private final boolean strict;

    private final Map<String, TableBinding> tables;

    private final Map<Class<?>, TableBinding> protectedEntities;

    private final Set<String> unqualifiedTables;

    private final int mapperCount;

    private final Cache<StatementSqlKey, SingleTablePlan> plans = Caffeine.newBuilder()
            .maximumWeight(MAX_PLAN_CACHE_WEIGHT)
            .weigher(SelectIsolationRewriter::weighPlan)
            .expireAfterAccess(PLAN_IDLE_TTL)
            .build();

    SelectIsolationRewriter(Configuration configuration, DataIsolationStrategy... strategies) {
        this(configuration, false, Set.of(), strategies);
    }

    SelectIsolationRewriter(Configuration configuration, boolean strict, Set<Class<?>> publicEntities,
                            DataIsolationStrategy... strategies) {
        this(configuration, PARSER_EXECUTOR, strict, publicEntities, strategies);
    }

    /**
     * 借用指定解析执行器，由提供者管理关闭；用于独立验证排队、拒绝和取消边界。
     */
    SelectIsolationRewriter(Configuration configuration, ExecutorService parserExecutor, DataIsolationStrategy... strategies) {
        this(configuration, parserExecutor, false, Set.of(), strategies);
    }

    private SelectIsolationRewriter(Configuration configuration, ExecutorService parserExecutor, boolean strict, Set<Class<?>> publicEntities,
                                    DataIsolationStrategy... strategies) {
        this.parserExecutor = Objects.requireNonNull(parserExecutor, "argument parserExecutor must not null");
        this.strict = strict;
        List<Class<?>> mappers = List.copyOf(configuration.getMapperRegistry().getMappers());
        mapperCount = mappers.size();
        Map<String, TableBinding> registered = new HashMap<>();
        Set<String> unqualified = new HashSet<>();
        Set<String> qualified = new HashSet<>();
        Set<Class<?>> entities = new HashSet<>();
        Map<Class<?>, TableBinding> protectedTypes = new HashMap<>();
        for (Class<?> mapper : mappers) {
            if (!BaseMapper.class.isAssignableFrom(mapper)) {
                continue;
            }
            TableInfo table = TableInfoFactory.ofMapperClass(mapper);
            if (table == null) {
                throw new IllegalArgumentException("Cannot resolve mapper entity for isolation: " + mapper.getName());
            }
            if (!entities.add(table.getEntityClass())) {
                continue;
            }
            EntityMetadata entity = new EntityMetadata(table.getEntityClass(), table.getPropertyColumnMapping());
            TableBinding binding = bindStrategies(entity, strategies);
            validateEntityCoverage(binding, publicEntities);
            String name = simpleName(table.getTableName());
            if (!binding.strategies().isEmpty()) {
                protectedTypes.put(entity.type(), binding);
            }
            if (table.getTableName().contains(WindConstants.DOT) || table.getSchema() != null && !table.getSchema().isBlank()) {
                if (strict) {
                    throw new IllegalStateException("Strict isolation does not support schema-qualified mappings: " + entity.type().getName());
                }
                qualified.add(name);
            } else {
                unqualified.add(name);
            }
            TableBinding previous = registered.putIfAbsent(name, binding);
            if (previous != null && !previous.signatures().equals(binding.signatures())) {
                throw new IllegalArgumentException("Conflicting isolation mappings for table: " + name);
            }
        }
        tables = Map.copyOf(registered);
        protectedEntities = Map.copyOf(protectedTypes);
        for (Class<?> publicEntity : publicEntities) {
            if (!entities.contains(publicEntity)) {
                throw new IllegalStateException("Public entity has no mapper in this SqlSessionFactory: " + publicEntity.getName());
            }
        }
        unqualified.removeAll(qualified);
        unqualifiedTables = Set.copyOf(unqualified);
        try {
            log.debug("Read isolation metadata ready: mapperCount={}, tableCount={}, protectedEntityCount={}, strict={}",
                    mapperCount, tables.size(), protectedEntities.size(), strict);
        } catch (RuntimeException ignored) {
            // 元数据已成功建立，诊断提交失败不影响查询接入。
        }
    }

    private TableBinding bindStrategies(EntityMetadata entity, DataIsolationStrategy[] strategies) {
        List<DataIsolationStrategy> applicable = new ArrayList<>();
        List<Object> signatures = new ArrayList<>();
        for (DataIsolationStrategy strategy : strategies) {
            if (!strategy.supports(entity)) {
                continue;
            }
            applicable.add(strategy);
            signatures.add(List.of(strategy, strategy.mappingSignature(entity)));
        }
        return new TableBinding(entity, List.copyOf(applicable), List.copyOf(signatures));
    }

    private void validateEntityCoverage(TableBinding binding, Set<Class<?>> publicEntities) {
        if (!strict) {
            return;
        }
        Class<?> entityType = binding.entity().type();
        boolean declaredPublic = publicEntities.contains(entityType);
        if (binding.strategies().isEmpty() && !declaredPublic) {
            throw new IllegalStateException("Entity has no isolation strategy or public declaration: " + entityType.getName());
        }
        if (!binding.strategies().isEmpty() && declaredPublic) {
            throw new IllegalStateException("Public entity also matches an isolation strategy: " + entityType.getName());
        }
    }

    int mapperCount() {
        return mapperCount;
    }

    void validateRequiredEntities(Class<?>... requiredEntities) {
        for (Class<?> required : requiredEntities) {
            if (!protectedEntities.containsKey(required)) {
                throw new IllegalStateException("Required entity has no protected mapper in this SqlSessionFactory: " + required.getName());
            }
        }
    }

    void validateRequiredEntities(DataIsolationStrategy requiredStrategy, Class<?>... requiredEntities) {
        for (Class<?> required : requiredEntities) {
            TableBinding binding = protectedEntities.get(required);
            if (binding == null || binding.strategies().stream().noneMatch(strategy -> strategy == requiredStrategy)) {
                throw new IllegalStateException("Required entity is not protected by the specified isolation strategy: " + required.getName());
            }
        }
    }

    BoundSql rewrite(MappedStatement statement, BoundSql original) {
        Map<Class<?>, List<Function<QueryContext, Condition>>> additionalConditions =
                FlexQueryIsolationConditions.additionalConditions(original.getParameterObject());
        StatementSqlKey key = new StatementSqlKey(statement.getId(), original.getSql());
        SingleTablePlan cached = plans.getIfPresent(key);
        if (cached != null) {
            if (cached.binding().strategies().isEmpty() && additionalConditions.isEmpty()) {
                logRewriteStatus(statement, "Read isolation skipped: statement={}, reason={}", "cached-unmanaged-query");
                return original;
            }
            validateTargets(statement, Set.of(cached.binding().entity().type()), additionalConditions.keySet());
            BoundSql adapted = MybatisFlexReadParameters.adapt(statement, original);
            if (adapted.getParameterMappings().size() == cached.originalParamCount()) {
                return rewriteSingleTable(statement, adapted, cached, additionalConditions);
            }
        }
        return parseAndRewrite(statement, original, key, additionalConditions);
    }

    private BoundSql parseAndRewrite(MappedStatement statement, BoundSql original, StatementSqlKey key,
                                     Map<Class<?>, List<Function<QueryContext, Condition>>> additionalConditions) {
        CCJSqlParser[] parser = new CCJSqlParser[1];
        Select select;
        try {
            if (!(CCJSqlParserUtil.parse(key.sql(), parserExecutor,
                    configured -> parser[0] = configured.withDollarQuotedStringTags(true)) instanceof Select parsed)) {
                throw new IllegalStateException("Read isolation requires a SELECT statement: " + statement.getId());
            }
            select = parsed;
            validateSqlTokens(statement, parser[0]);
        } catch (JSQLParserException | TokenMgrException | RejectedExecutionException exception) {
            throw new IllegalStateException("Cannot parse query for read isolation: " + statement.getId(), controlCause(exception));
        }
        QueryShape shape = new QueryShape(parser[0].getASTRoot());
        validateQueryAccess(statement, select, shape);
        if (!hasIsolatedTable(shape) && additionalConditions.isEmpty()) {
            logRewriteStatus(statement, "Read isolation skipped: statement={}, reason={}", "no-matching-strategy");
            if (!shape.nested && select instanceof PlainSelect query && supportsPlainQuery(query)
                    && query.getFromItem() instanceof Table table) {
                TableBinding binding = tables.get(simpleName(table.getName()));
                if (binding != null && binding.strategies().isEmpty()) {
                    cachePlan(key, query, table, binding);
                }
            }
            return original;
        }

        List<PlainSelect> leaves = collectValidatedLeaves(statement, select, shape);
        Set<Class<?>> leafEntities = new HashSet<>();
        for (PlainSelect leaf : leaves) {
            Table table = (Table) leaf.getFromItem();
            leafEntities.add(tables.get(simpleName(table.getName())).entity().type());
        }
        validateTargets(statement, leafEntities, additionalConditions.keySet());
        BoundSql adapted = MybatisFlexReadParameters.adapt(statement, original);
        if (!shape.nested && select instanceof PlainSelect query && query.getFromItem() instanceof Table table) {
            TableBinding binding = tables.get(simpleName(table.getName()));
            SingleTablePlan plan = SingleTablePlan.create(query, table, binding);
            if (plan != null && adapted.getParameterMappings().size() == plan.originalParamCount()) {
                BoundSql result = rewriteSingleTable(statement, adapted, plan, additionalConditions);
                plans.put(key, plan);
                return result;
            }
        }
        ParameterBindings parameters = new ParameterBindings(statement, adapted);
        boolean changed = false;
        for (PlainSelect leaf : leaves) {
            if (isolateLeaf(statement, leaf, parameters, additionalConditions)) {
                changed = true;
            }
        }
        if (!changed) {
            logRewriteStatus(statement, "Read isolation unchanged: statement={}, reason={}", "no-added-condition");
            return adapted;
        }

        BoundSql result = parameters.render(select);
        logRewrittenQuery(statement, leaves.size(), result);
        return result;
    }

    // 解析器异常可能包含 SQL 原文，仅保留调用方需要处理的执行控制类型。
    private static @Nullable Throwable controlCause(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                return new InterruptedException();
            }
            if (cause instanceof TimeoutException) {
                return new TimeoutException();
            }
            if (cause instanceof RejectedExecutionException) {
                return new RejectedExecutionException();
            }
        }
        return null;
    }

    private void logRewriteStatus(MappedStatement statement, String message, String reason) {
        try {
            log.debug(message, statement.getId(), reason);
        } catch (RuntimeException ignored) {
            // 日志链故障不改变已判定的查询路径，也不递归记录诊断失败。
        }
    }

    private void logRewrittenQuery(MappedStatement statement, int leafCount, BoundSql result) {
        try {
            if (log.isTraceEnabled()) {
                log.trace("Read isolation rewritten: statement={}, leafCount={}, parameterCount={}",
                        statement.getId(), leafCount, result.getParameterMappings().size());
            }
        } catch (RuntimeException ignored) {
            // 参数和 SQL 已完成绑定，展示失败不回退或中止查询。
        }
    }

    private void logResolvingStrategy(MappedStatement statement, TableBinding binding, DataIsolationStrategy strategy) {
        try {
            if (log.isTraceEnabled()) {
                log.trace("Resolving read isolation: statement={}, entity={}, strategy={}",
                        statement.getId(), binding.entity().type().getName(), strategy.getClass().getName());
            }
        } catch (RuntimeException ignored) {
            // 这里只隔离日志失败，策略自身的执行异常仍向外传播。
        }
    }

    private void validateQueryAccess(MappedStatement statement, Select select, QueryShape shape) {
        if (shape.hasUnsupportedQuery || select instanceof TableStatement) {
            throw unsupported(statement);
        }
        if (!strict) {
            return;
        }
        if (shape.hasWith) {
            throw unsupported(statement);
        }
        for (String name : shape.tableNames) {
            if (name.contains(".") || !tables.containsKey(simpleName(name))) {
                throw new IllegalStateException("Query table has no isolation mapping: " + name + ", statement=" + statement.getId());
            }
        }
    }

    private boolean hasIsolatedTable(QueryShape shape) {
        return shape.tableNames.stream().map(SelectIsolationRewriter::simpleName)
                .map(tables::get).anyMatch(binding -> binding != null && !binding.strategies().isEmpty());
    }

    private void cachePlan(StatementSqlKey key, PlainSelect query, Table table, TableBinding binding) {
        SingleTablePlan plan = SingleTablePlan.create(query, table, binding);
        if (plan != null) {
            plans.put(key, plan);
        }
    }

    private static int weighPlan(StatementSqlKey key, SingleTablePlan plan) {
        long indices = (long) plan.beforeWhereParamIndices().length + plan.afterWhereParamIndices().length;
        long weight = 64L + key.statementId().length() + key.sql().length()
                + plan.sqlPrefix().length() + plan.sqlSuffix().length() + indices * Integer.BYTES;
        return (int) Math.min(Integer.MAX_VALUE, weight);
    }

    private void validateTargets(MappedStatement statement, Set<Class<?>> entities, Set<Class<?>> targets) {
        if (!entities.containsAll(targets)) {
            throw new IllegalArgumentException("Query isolation condition targets an entity absent from root queries: " + statement.getId());
        }
    }

    private BoundSql rewriteSingleTable(MappedStatement statement, BoundSql adapted, SingleTablePlan plan,
                                        Map<Class<?>, List<Function<QueryContext, Condition>>> additionalConditions) {
        ParameterBindings parameters = new ParameterBindings(statement, adapted);
        QueryContext context = new QueryContext(statement.getId(), plan.tableFullName(), plan.qualifier(), plan.binding().entity());
        Expression condition = resolveConditions(statement, plan.binding(), context, parameters, additionalConditions);
        if (condition == null) {
            logRewriteStatus(statement, "Read isolation unchanged: statement={}, reason={}", "no-added-condition");
            return adapted;
        }
        BoundSql result = parameters.render(plan, condition);
        logRewrittenQuery(statement, 1, result);
        return result;
    }

    private List<PlainSelect> collectValidatedLeaves(MappedStatement statement, Select select, QueryShape shape) {
        if (shape.hasWith) {
            throw unsupported(statement);
        }
        List<PlainSelect> leaves = new ArrayList<>();
        Set<ParenthesedSelect> allowed = new HashSet<>();
        collectQueryLeaves(statement, select, false, leaves, allowed);
        for (PlainSelect leaf : leaves) {
            if (leaf.getWhere() != null) {
                Table outer = (Table) leaf.getFromItem();
                String outerName = simpleName(outer.getAlias() == null ? outer.getName() : outer.getAlias().getName());
                collectPositiveExists(statement, leaf.getWhere(), outerName, allowed);
            }
        }
        // 原始解析树中的每个子查询都必须属于结构包装或已验证的 EXISTS。
        if (!allowed.equals(shape.subqueries)) {
            throw unsupported(statement);
        }
        return leaves;
    }

    /**
     * 派生表外层保留原有计数、过滤和分页，仅向实际读取物理表的叶查询追加隔离。
     * UNION 的各分支独立处理，不把某个分支的实体或范围借给其他分支。
     */
    private void collectQueryLeaves(MappedStatement statement, Select select, boolean fromDerivedTable,
                                    List<PlainSelect> leaves, Set<ParenthesedSelect> allowed) {
        if (select instanceof ParenthesedSelect wrapper) {
            validateQueryWrapper(statement, wrapper, fromDerivedTable);
            allowed.add(wrapper);
            collectQueryLeaves(statement, wrapper.getSelect(), false, leaves, allowed);
            return;
        }
        if (select instanceof SetOperationList union) {
            validateUnionQuery(statement, union);
            for (Select branch : union.getSelects()) {
                collectQueryLeaves(statement, branch, false, leaves, allowed);
            }
            return;
        }
        if (!(select instanceof PlainSelect query)) {
            throw unsupported(statement);
        }
        if (!supportsPlainQuery(query)) {
            throw unsupported(statement);
        }
        if (query.getFromItem() instanceof ParenthesedSelect source) {
            if (source.getAlias() == null) {
                throw unsupported(statement);
            }
            collectQueryLeaves(statement, source, true, leaves, allowed);
            return;
        }
        if (!(query.getFromItem() instanceof Table table) || !tables.containsKey(simpleName(table.getName()))) {
            throw unsupported(statement);
        }
        leaves.add(query);
    }

    private void validateQueryWrapper(MappedStatement statement, ParenthesedSelect wrapper, boolean fromDerivedTable) {
        if (wrapper.getClass() != ParenthesedSelect.class) {
            throw unsupported(statement);
        }
        if (wrapper.getOrderByElements() != null || wrapper.getLimit() != null || wrapper.getOffset() != null
                || wrapper.getFetch() != null || wrapper.getLimitBy() != null || wrapper.getForMode() != null) {
            throw unsupported(statement);
        }
        if (!fromDerivedTable && wrapper.getAlias() != null) {
            throw unsupported(statement);
        }
        if (wrapper.getPivot() != null || wrapper.getUnPivot() != null || wrapper.getSampleClause() != null) {
            throw unsupported(statement);
        }
        if (wrapper.getWithItemsList() != null && !wrapper.getWithItemsList().isEmpty()) {
            throw unsupported(statement);
        }
    }

    private void validateUnionQuery(MappedStatement statement, SetOperationList union) {
        for (var operation : union.getOperations()) {
            if (!(operation instanceof UnionOp) || !UNION_MODIFIERS.contains(operation.getModifier().trim().toUpperCase(Locale.ROOT))) {
                throw unsupported(statement);
            }
        }
        if (union.getFetch() != null || union.getLimitBy() != null || union.getForMode() != null || union.getSampleClause() != null) {
            throw unsupported(statement);
        }
    }

    private boolean supportsPlainQuery(PlainSelect query) {
        if (query.getJoins() != null && !query.getJoins().isEmpty()) {
            return false;
        }
        if (query.getIntoTables() != null || query.getTop() != null || query.getSkip() != null || query.getFirst() != null) {
            return false;
        }
        if (query.getFetch() != null || query.getOracleHierarchical() != null || query.getKsqlWindow() != null || hasUnsupportedClauses(query)) {
            return false;
        }
        return query.getDistinct() == null || query.getDistinct().getOnSelectItems() == null;
    }

    private boolean isolateLeaf(MappedStatement statement, PlainSelect query, ParameterBindings parameters,
                                Map<Class<?>, List<Function<QueryContext, Condition>>> additionalConditions) {
        Table table = (Table) query.getFromItem();
        TableBinding binding = tables.get(simpleName(table.getName()));
        String qualifier = table.getAlias() == null ? table.getFullyQualifiedName() : table.getAlias().getName();
        QueryContext context = new QueryContext(statement.getId(), table.getFullyQualifiedName(), qualifier, binding.entity());
        Expression condition = resolveConditions(statement, binding, context, parameters, additionalConditions);
        if (condition == null) {
            return false;
        }
        query.setWhere(appendCondition(query.getWhere(), condition));
        return true;
    }

    private static Expression appendCondition(@Nullable Expression where, Expression condition) {
        if (where == null) {
            return condition;
        }
        return new AndExpression(new ParenthesedExpressionList<>(where), new ParenthesedExpressionList<>(condition));
    }

    private @Nullable Expression resolveConditions(MappedStatement statement, TableBinding binding, QueryContext context,
                                                    ParameterBindings parameters,
                                                    Map<Class<?>, List<Function<QueryContext, Condition>>> additionalConditions) {
        Expression condition = null;
        for (DataIsolationStrategy strategy : binding.strategies()) {
            logResolvingStrategy(statement, binding, strategy);
            List<Condition> conditions = Objects.requireNonNull(strategy.resolve(context), "isolation conditions");
            for (Condition resolved : conditions) {
                Expression predicate = createIsolationPredicate(statement, resolved, parameters, context);
                Expression grouped = new ParenthesedExpressionList<>(predicate);
                condition = condition == null ? grouped : new AndExpression(condition, grouped);
            }
        }
        for (Function<QueryContext, Condition> factory : additionalConditions.getOrDefault(binding.entity().type(), List.of())) {
            Condition resolved = Objects.requireNonNull(factory.apply(context), "additional isolation condition");
            Expression predicate = createIsolationPredicate(statement, resolved, parameters, context);
            Expression grouped = new ParenthesedExpressionList<>(predicate);
            condition = condition == null ? grouped : new AndExpression(condition, grouped);
        }
        return condition;
    }

    private Expression createIsolationPredicate(MappedStatement statement, Condition condition, ParameterBindings parameters,
                                                @Nullable QueryContext relationRoot) {
        Expression expression;
        CCJSqlParser[] parsed = new CCJSqlParser[1];
        try {
            expression = CCJSqlParserUtil.parseCondExpression(condition.sql(), false,
                    parser -> parsed[0] = parser.withDollarQuotedStringTags(true));
            validateSqlTokens(statement, parsed[0]);
        } catch (JSQLParserException | TokenMgrException exception) {
            throw new IllegalArgumentException("Cannot parse isolation condition", controlCause(exception));
        }
        QueryShape shape = new QueryShape(parsed[0].getASTRoot());
        List<RelationIsolationPredicate.Relation> relations = List.of();
        if (shape.nested || !shape.tableNames.isEmpty()) {
            if (relationRoot == null || shape.hasWith || shape.hasUnsupportedQuery) {
                throw new IllegalArgumentException("Isolation relation constraints must not contain subqueries");
            }
            relations = new RelationIsolationPredicate(relationRoot, table -> relationContext(statement, table))
                    .validate(expression, shape.subqueries);
        }
        /*
         * 原策略参数先取得身份，再追加各内表约束；最终输出统一按 SQL 位置重排。
         * 只调用显式关系入口，不递归套用内表的独立资源权限。
         */
        parameters.bindConditionParameters(expression, condition.values());
        appendRelationConstraints(statement, relations, parameters);
        return expression;
    }

    private void appendRelationConstraints(MappedStatement statement, List<RelationIsolationPredicate.Relation> relations,
                                           ParameterBindings parameters) {
        for (RelationIsolationPredicate.Relation relation : relations) {
            for (QueryContext table : relation.tables()) {
                TableBinding binding = tables.get(simpleName(table.tableName()));
                for (DataIsolationStrategy strategy : binding.strategies()) {
                    List<Condition> constraints = Objects.requireNonNull(strategy.resolveRelation(table), "isolation relation conditions");
                    for (Condition constraint : constraints) {
                        Expression inner = createIsolationPredicate(statement, constraint, parameters, null);
                        PlainSelect query = relation.query();
                        query.setWhere(new AndExpression(new ParenthesedExpressionList<>(query.getWhere()), new ParenthesedExpressionList<>(inner)));
                    }
                }
            }
        }
    }

    private QueryContext relationContext(MappedStatement statement, Table table) {
        TableBinding binding = tables.get(simpleName(table.getName()));
        if (binding == null || !unqualifiedTables.contains(simpleName(table.getName()))
                || table.getName().contains(".") || !table.getFullyQualifiedName().equals(table.getName())
                || table.getPivot() != null || table.getUnPivot() != null) {
            throw new IllegalArgumentException("Isolation relation requires an unqualified registered table: " + statement.getId());
        }
        return new QueryContext(statement.getId(), table.getFullyQualifiedName(), table.getAlias().getName(), binding.entity());
    }

    /**
     * 解析是 CPU 工作，按可用处理器限制并发。等待队列容纳 2048 项，满载时明确拒绝。
     * 池随模块共享，不随 Mapper 刷新重建；守护线程不继承请求上下文，闲置一分钟后回收。
     * 语法解析使用原生执行器，不附加业务请求的 TaskDecorator。
     */
    private static ExecutorService createParserExecutor() {
        int poolSize = Math.max(4, Runtime.getRuntime().availableProcessors());
        ThreadPoolExecutor executor = new ThreadPoolExecutor(poolSize, poolSize, 1, TimeUnit.MINUTES,
                new ArrayBlockingQueue<>(2048),
                Thread.ofPlatform().daemon(true).inheritInheritableThreadLocals(false).name(THREAD_NAME_PREFIX, 0).factory(),
                new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    // 只沿保持正向语义的布尔分支收集。其他位置的子查询由完整解析树比对统一拒绝。
    private void collectPositiveExists(MappedStatement statement, Expression expression, String outerName,
                                       Set<ParenthesedSelect> allowed) {
        if (expression instanceof ParenthesedExpressionList<?> group && group.size() == 1) {
            collectPositiveExists(statement, group.getFirst(), outerName, allowed);
        } else if (expression instanceof AndExpression and) {
            collectPositiveExists(statement, and.getLeftExpression(), outerName, allowed);
            collectPositiveExists(statement, and.getRightExpression(), outerName, allowed);
        } else if (expression instanceof OrExpression or) {
            collectPositiveExists(statement, or.getLeftExpression(), outerName, allowed);
            collectPositiveExists(statement, or.getRightExpression(), outerName, allowed);
        } else if (expression instanceof IsBooleanExpression test && test.isTrue() != test.isNot()) {
            collectPositiveExists(statement, test.getLeftExpression(), outerName, allowed);
        } else if (expression instanceof ExistsExpression exists && !exists.isNot()) {
            allowed.add(validateExistsSubquery(statement, exists, outerName));
        }
    }

    private ParenthesedSelect validateExistsSubquery(MappedStatement statement, ExistsExpression expression, String outerName) {
        if (!(expression.getRightExpression() instanceof ParenthesedSelect subquery)
                || !(subquery.getSelect() instanceof PlainSelect inner) || !(inner.getFromItem() instanceof Table table)) {
            throw unsupported(statement);
        }
        if (subquery.getWithItemsList() != null && !subquery.getWithItemsList().isEmpty()) {
            throw unsupported(statement);
        }
        validateExistsQuery(statement, inner);
        if (subquery.getASTNode() == null) {
            throw unsupported(statement);
        }

        Set<String> names = new HashSet<>();
        names.add(outerName);
        registerExistsTable(statement, table, names);
        validateExistsJoin(statement, inner.getJoins(), names);
        return subquery;
    }

    /**
     * 原业务 SQL 的 EXISTS 只判断记录存在性，不接受分页、聚合、写入或锁。
     * 与策略生成的关系谓词分开校验，此处不增加关联键或独立权限条件。
     *
     * @param statement 当前查询语句
     * @param query     EXISTS 内层查询
     */
    private void validateExistsQuery(MappedStatement statement, PlainSelect query) {
        if (query.getSelectItems().size() != 1
                || !(query.getSelectItems().getFirst().getExpression() instanceof LongValue value) || value.getValue() != 1) {
            throw unsupported(statement);
        }
        if (query.getLimit() != null || query.getOffset() != null || query.getFetch() != null
                || query.getTop() != null || query.getSkip() != null || query.getFirst() != null) {
            throw unsupported(statement);
        }
        if (query.getHaving() != null || query.getGroupBy() != null || query.getOrderByElements() != null) {
            throw unsupported(statement);
        }
        if (query.getIntoTables() != null || query.getOracleHierarchical() != null || query.getKsqlWindow() != null) {
            throw unsupported(statement);
        }
        if (query.getForMode() != null || query.getForUpdateTable() != null || query.getWait() != null || query.isNoWait()) {
            throw unsupported(statement);
        }
        if (hasUnsupportedClauses(query)) {
            throw unsupported(statement);
        }
    }

    private void validateExistsJoin(MappedStatement statement, @Nullable List<Join> joins, Set<String> names) {
        if (joins == null || joins.isEmpty()) {
            return;
        }
        if (joins.size() != 1) {
            throw unsupported(statement);
        }
        Join join = joins.getFirst();
        if (join.isSimple() || join.isOuter() || join.isLeft() || join.isRight() || join.isFull()) {
            throw unsupported(statement);
        }
        if (join.isCross() || join.isNatural() || join.isSemi() || join.isApply() || join.isStraight() || join.isWindowJoin()) {
            throw unsupported(statement);
        }
        if (!join.getUsingColumns().isEmpty() || join.getOnExpressions().size() != 1 || !(join.getRightItem() instanceof Table joined)) {
            throw unsupported(statement);
        }
        registerExistsTable(statement, joined, names);
    }

    /**
     * 内表必须已登记且没有隔离策略；通过校验后再登记名称，拒绝别名遮蔽或重复。
     *
     * @param statement 当前查询语句
     * @param table     待登记的内表
     * @param names     已占用的表名或别名，包含外层查询名称
     */
    private void registerExistsTable(MappedStatement statement, Table table, Set<String> names) {
        TableBinding binding = tables.get(simpleName(table.getName()));
        if (binding == null || !binding.strategies().isEmpty() || !unqualifiedTables.contains(simpleName(table.getName()))) {
            throw unsupported(statement);
        }
        if (table.getName().contains(".") || !table.getFullyQualifiedName().equals(table.getName())) {
            throw unsupported(statement);
        }
        if (table.getPivot() != null || table.getUnPivot() != null) {
            throw unsupported(statement);
        }
        String name = simpleName(table.getAlias() == null ? table.getName() : table.getAlias().getName());
        if (!names.add(name)) {
            throw unsupported(statement);
        }
    }

    /**
     * 检查解析器实际消费的完整 token 链，避免被当作注释的内容在数据库中执行。
     * Statement 可在分号处结束，须先取得 EOF，才能覆盖分号后的注释；不接受第二条语句。
     */
    private void validateSqlTokens(MappedStatement statement, CCJSqlParser parser) {
        if (parser.getToken(0).kind != CCJSqlParserConstants.EOF
                && parser.getNextToken().kind != CCJSqlParserConstants.EOF) {
            throw new IllegalStateException("Unsupported SQL statement tail: " + statement.getId());
        }
        Token twoBack = null;
        Token previous = null;
        for (Token token = parser.getASTRoot().jjtGetFirstToken(); token != null;
             twoBack = previous, previous = token, token = token.next) {
            for (Token comment = token.specialToken; comment != null; comment = comment.specialToken) {
                validateSqlComment(statement, comment.image);
            }
            boolean unicodeEscape = token.kind == CCJSqlParserConstants.S_IDENTIFIER && "UESCAPE".equalsIgnoreCase(token.image)
                    && previous != null && isQuotedToken(previous);
            if (token.kind == CCJSqlParserConstants.S_DOLLAR_QUOTED_STRING || unicodeEscape) {
                throw new IllegalStateException("Unsupported SQL quoted literal: " + statement.getId());
            }
            if (isQuotedToken(token)) {
                validateQuotedToken(statement, twoBack, previous, token);
                continue;
            }
            // 默认词法配置把 # 当操作符或标识符，MySQL 却会从此处忽略行尾，可能吞掉追加条件。
            if (token.kind != CCJSqlParserConstants.EOF && token.image.indexOf('#') >= 0) {
                throw new IllegalStateException("Unsupported SQL comment syntax: " + statement.getId());
            }
            if ("(".equals(token.image) && token.next != null && token.next.kind == K_TABLE) {
                throw unsupported(statement);
            }
        }
    }

    private boolean isQuotedToken(Token token) {
        return token.kind == CCJSqlParserConstants.S_CHAR_LITERAL || token.kind == CCJSqlParserConstants.S_QUOTED_IDENTIFIER;
    }

    /**
     * 不按数据库 SQL mode 猜测反斜杠是否转义引号；标准双写引号不受影响。
     */
    private void validateQuotedToken(MappedStatement statement, @Nullable Token twoBack, @Nullable Token previous, Token token) {
        String text = token.image;
        int last = text.length() - 1;
        if (last < 1 || hasLiteralPrefix(twoBack, previous, token)) {
            throw new IllegalStateException("Unsupported SQL quoted literal: " + statement.getId());
        }
        char delimiter = text.charAt(0);
        boolean allowed = token.kind == CCJSqlParserConstants.S_CHAR_LITERAL
                ? delimiter == '\'' : delimiter == '`' || delimiter == '"';
        if (!allowed || text.charAt(last) != delimiter) {
            throw new IllegalStateException("Unsupported SQL quoted literal: " + statement.getId());
        }
        int backslashes = 0;
        for (int i = 1; i <= last; i++) {
            char current = text.charAt(i);
            if (current == '\\') {
                backslashes++;
                continue;
            }
            if (current == delimiter) {
                if (backslashes % 2 != 0) {
                    throw new IllegalStateException("Unsupported SQL quoted literal: " + statement.getId());
                }
                if (i < last) {
                    if (i + 1 == last || text.charAt(i + 1) != delimiter) {
                        throw new IllegalStateException("Unsupported SQL quoted literal: " + statement.getId());
                    }
                    i++;
                }
            }
            backslashes = 0;
        }
    }

    private boolean hasLiteralPrefix(@Nullable Token twoBack, @Nullable Token previous, Token token) {
        if (previous == null || !adjacent(previous, token)) {
            return false;
        }
        return switch (previous.kind) {
            case CCJSqlParserConstants.S_IDENTIFIER, CCJSqlParserConstants.S_LONG, CCJSqlParserConstants.S_DOUBLE -> true;
            // 十六进制 token 可能包含尾部空白，此时引号与数值并不相邻。
            case CCJSqlParserConstants.S_HEX -> !Character.isWhitespace(previous.image.codePointBefore(previous.image.length()));
            default -> "&".equals(previous.image) && twoBack != null && twoBack.kind == CCJSqlParserConstants.S_IDENTIFIER
                    && "u".equalsIgnoreCase(twoBack.image) && adjacent(twoBack, previous);
        };
    }

    private boolean adjacent(Token left, Token right) {
        return left.endLine == right.beginLine && left.endColumn + 1 == right.beginColumn;
    }

    private void validateSqlComment(MappedStatement statement, String comment) {
        if (comment.startsWith("/*")) {
            if (comment.startsWith("/*!") || comment.startsWith("/*M!") || comment.startsWith("/*m!")
                    || comment.indexOf("/*", 2) >= 0) {
                throw new IllegalStateException("Unsupported SQL comment syntax: " + statement.getId());
            }
            return;
        }
        if (comment.startsWith("--")) {
            // 长度为 2 的 token 也可能来自 -- 后直接换行；它没有可被隐藏的注释正文。
            if (comment.length() > 2 && comment.charAt(2) > ' ' && comment.charAt(2) != 127) {
                throw new IllegalStateException("Unsupported SQL comment syntax: " + statement.getId());
            }
            return;
        }
        throw new IllegalStateException("Unsupported SQL comment syntax: " + statement.getId());
    }

    private static String simpleName(String name) {
        String unquoted = name.replace("`", "").replace("\"", "").replace("[", "").replace("]", "");
        return unquoted.substring(unquoted.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    private IllegalStateException unsupported(MappedStatement statement) {
        return new IllegalStateException("Read isolation supports single-table SELECT only, optionally wrapped or combined by UNION: " + statement.getId());
    }

    /**
     * 升级解析器不扩大隔离查询契约；额外过滤、分页与 FROM 扩展需单独验证后才能支持。
     */
    static boolean hasUnsupportedClauses(PlainSelect query) {
        return query.getPreWhere() != null || query.getQualify() != null || query.getLimitBy() != null
                || query.getLateralViews() != null && !query.getLateralViews().isEmpty()
                || query.getIntoTempTable() != null || query.getMySqlSelectIntoClause() != null
                || query.getSampleClause() != null || query.getSettings() != null;
    }

    /**
     * 当前工厂中实体与适用策略的静态绑定；签名用于验证同名表的规则一致性。
     *
     * @param entity     实体元数据
     * @param strategies 适用策略
     * @param signatures 同名表映射的一致性签名
     * @author wuxp
     * @since 2026-10-30
     */
    private record TableBinding(EntityMetadata entity, List<DataIsolationStrategy> strategies, List<Object> signatures) {
    }

    private record StatementSqlKey(String statementId, String sql) {
    }

    /**
     * 只保存静态表绑定、文本和原参数位置。数组由本次反解析独占创建，发布后只读。
     */
    private record SingleTablePlan(TableBinding binding, String tableFullName, String qualifier,
                                   String sqlPrefix, String sqlSuffix, int originalParamCount,
                                   int[] beforeWhereParamIndices, int[] afterWhereParamIndices) {

        private static @Nullable SingleTablePlan create(PlainSelect query, Table table, TableBinding binding) {
            Expression where = query.getWhere();
            PlanDeParser renderer = new PlanDeParser();
            query.setWhere(appendCondition(where, renderer.marker));
            try {
                query.accept(renderer.getSelectVisitor(), null);
            } finally {
                query.setWhere(where);
            }
            if (!renderer.complete()) {
                return null;
            }
            String fullName = table.getFullyQualifiedName();
            String qualifier = table.getAlias() == null ? fullName : table.getAlias().getName();
            StringBuilder sql = renderer.getBuilder();
            return new SingleTablePlan(binding, fullName, qualifier,
                    sql.substring(0, renderer.split), sql.substring(renderer.split),
                    renderer.before.size() + renderer.after.size(), renderer.before.stream().mapToInt(Integer::intValue).toArray(),
                    renderer.after.stream().mapToInt(Integer::intValue).toArray());
        }
    }

    // 以节点身份定位插入点，避免在原 SQL 文本或字面量中查找哨兵字符串。
    private static final class PlanDeParser extends ExpressionDeParser {

        private final JdbcParameter marker = new JdbcParameter();
        private final List<Integer> before = new ArrayList<>();
        private final List<Integer> after = new ArrayList<>();
        private int split = -1;

        private PlanDeParser() {
            super(null, new StringBuilder());
            setSelectVisitor(new SelectDeParser(this, getBuilder()));
        }

        @Override
        public <S> StringBuilder visit(JdbcParameter parameter, S context) {
            if (parameter == marker) {
                split = getBuilder().length();
                return getBuilder();
            }
            List<Integer> indices = split < 0 ? before : after;
            indices.add(parameter.getIndex() - 1);
            return getBuilder().append('?');
        }

        private boolean complete() {
            int count = before.size() + after.size();
            Set<Integer> indices = new HashSet<>(before);
            indices.addAll(after);
            return split >= 0 && indices.size() == count && indices.stream().allMatch(index -> index >= 0 && index < count);
        }
    }

    /**
     * 单次改写的参数身份与输出顺序；原参数映射保留，新增值只进入附加参数。
     *
     * @author wuxp
     * @since 2026-11-09
     */
    private static final class ParameterBindings {

        private final MappedStatement statement;

        private final BoundSql original;

        private final List<ParameterMapping> bindings;

        private final Map<String, Object> additional;

        private final Set<String> reservedProperties;

        private @Nullable Map<HandlerKey, TypeHandler<?>> handlers;

        private ParameterBindings(MappedStatement statement, BoundSql original) {
            this.statement = statement;
            this.original = original;
            bindings = new ArrayList<>(original.getParameterMappings());
            additional = new LinkedHashMap<>(original.getAdditionalParameters());
            reservedProperties = parameterRoots(original.getParameterMappings());
        }

        private void bindConditionParameters(Expression expression, List<?> values) {
            List<JdbcParameter> placeholders = collectPlaceholders(expression);
            if (placeholders.size() != values.size()) {
                throw new IllegalArgumentException("Isolation condition parameter count does not match values");
            }
            for (int i = 0; i < placeholders.size(); i++) {
                Object value = values.get(i);
                String name = "windIsolation" + bindings.size();
                while (additional.containsKey(name) || reservedProperties.contains(name)) {
                    name += "Value";
                }
                Configuration configuration = statement.getConfiguration();
                if (value instanceof TypedValue typed) {
                    additional.put(name, typed.value());
                    bindings.add(new ParameterMapping.Builder(configuration, name, typed.javaType())
                            .typeHandler(handlerFor(typed)).jdbcType(typed.jdbcType()).build());
                } else {
                    additional.put(name, value);
                    Class<?> javaType = value == null ? Object.class : value.getClass();
                    bindings.add(new ParameterMapping.Builder(configuration, name, javaType).build());
                }
                placeholders.get(i).setIndex(bindings.size());
            }
        }

        // 优先使用当前工厂登记的实例。临时创建的处理器只在同一次改写中复用。
        private TypeHandler<?> handlerFor(TypedValue typed) {
            if (handlers == null) {
                handlers = new HashMap<>();
            }
            HandlerKey key = new HandlerKey(typed.javaType(), typed.typeHandler());
            return handlers.computeIfAbsent(key, type -> {
                TypeHandlerRegistry registry = statement.getConfiguration().getTypeHandlerRegistry();
                TypeHandler<?> registered = registry.getMappingTypeHandler(type.handler());
                return registered != null ? registered : registry.getInstance(type.javaType(), type.handler());
            });
        }

        private record HandlerKey(Class<?> javaType, Class<? extends TypeHandler<?>> handler) {
        }

        /**
         * 使用与最终 SQL 输出一致的遍历器，避免普通 Visitor 漏掉 ESCAPE、FROM/FOR 等位置的参数。
         *
         * @param expression 策略提供的参数化条件
         * @return 按 SQL 输出顺序排列的位置占位符
         */
        private List<JdbcParameter> collectPlaceholders(Expression expression) {
            List<JdbcParameter> placeholders = new ArrayList<>();
            StringBuilder buffer = new StringBuilder();
            ExpressionDeParser collector = new ExpressionDeParser(null, buffer) {
                @Override
                public <S> StringBuilder visit(JdbcNamedParameter parameter, S context) {
                    throw new IllegalArgumentException("Isolation condition must use positional placeholders");
                }

                @Override
                public <S> StringBuilder visit(JdbcParameter parameter, S context) {
                    if (parameter.isUseFixedIndex()) {
                        throw new IllegalArgumentException("Isolation condition must use positional placeholders");
                    }
                    placeholders.add(parameter);
                    return super.visit(parameter, context);
                }
            };
            collector.setSelectVisitor(new SelectDeParser(collector, buffer));
            expression.accept(collector);
            return placeholders;
        }

        private BoundSql render(Select select) {
            StringBuilder sql = new StringBuilder();
            List<ParameterMapping> ordered = new ArrayList<>(bindings.size());
            ExpressionDeParser expressions = bindingDeParser(sql, ordered);
            select.accept(expressions.getSelectVisitor(), null);
            return boundSql(sql, ordered);
        }

        private BoundSql render(SingleTablePlan plan, Expression condition) {
            StringBuilder sql = new StringBuilder(plan.sqlPrefix());
            List<ParameterMapping> ordered = new ArrayList<>(bindings.size());
            for (int index : plan.beforeWhereParamIndices()) {
                ordered.add(bindings.get(index));
            }
            // 关系内表约束可能穿插在策略参数中，仍须按最终谓词的输出顺序取绑定。
            condition.accept(bindingDeParser(sql, ordered));
            sql.append(plan.sqlSuffix());
            for (int index : plan.afterWhereParamIndices()) {
                ordered.add(bindings.get(index));
            }
            return boundSql(sql, ordered);
        }

        private ExpressionDeParser bindingDeParser(StringBuilder sql, List<ParameterMapping> ordered) {
            Set<Integer> visited = new HashSet<>();
            ExpressionDeParser expressions = new ExpressionDeParser(null, sql) {
                @Override
                public <S> StringBuilder visit(JdbcParameter parameter, S context) {
                    appendBinding(parameter, ordered, visited);
                    return getBuilder().append('?');
                }
            };
            expressions.setSelectVisitor(new SelectDeParser(expressions, sql));
            return expressions;
        }

        private BoundSql boundSql(StringBuilder sql, List<ParameterMapping> ordered) {
            if (ordered.size() != bindings.size()) {
                throw new IllegalStateException("Unsupported parameter placement in isolation query: " + statement.getId());
            }
            BoundSql result = new BoundSql(statement.getConfiguration(), sql.toString(), ordered, original.getParameterObject());
            additional.forEach(result::setAdditionalParameter);
            return result;
        }

        private void appendBinding(JdbcParameter parameter, List<ParameterMapping> ordered, Set<Integer> visited) {
            Integer index = parameter.getIndex();
            if (index == null || index < 1 || index > bindings.size() || !visited.add(index)) {
                throw new IllegalStateException("Unsupported JDBC parameter in isolation query");
            }
            ordered.add(bindings.get(index - 1));
        }

        private static Set<String> parameterRoots(List<ParameterMapping> mappings) {
            Set<String> roots = new HashSet<>();
            for (ParameterMapping mapping : mappings) {
                String property = mapping.getProperty();
                int end = property.length();
                int dot = property.indexOf('.');
                int bracket = property.indexOf('[');
                if (dot >= 0) {
                    end = dot;
                }
                if (bracket >= 0 && bracket < end) {
                    end = bracket;
                }
                roots.add(property.substring(0, end));
            }
            return roots;
        }
    }

    /**
     * 遍历完整解析树识别子查询，只从 FROM 关系收集表，避免把投影别名当成物理表。
     *
     * @author wuxp
     * @since 2026-10-16
     */
    private static final class QueryShape {

        private final Set<String> tableNames = new HashSet<>();

        private boolean nested;

        private boolean hasWith;

        private boolean hasUnsupportedQuery;

        private final Set<ParenthesedSelect> subqueries = new HashSet<>();

        private QueryShape(Node root) {
            Deque<Node> pending = new ArrayDeque<>();
            pending.push(root);
            while (!pending.isEmpty()) {
                Node node = pending.pop();
                recordQueryNode(node);
                for (int i = 0; i < node.jjtGetNumChildren(); i++) {
                    pending.push(node.jjtGetChild(i));
                }
            }
        }

        private void recordQueryNode(Node node) {
            int nodeType = node.getId();
            boolean unsupportedQuery = switch (nodeType) {
                case CCJSqlParserTreeConstants.JJTFROMQUERY, CCJSqlParserTreeConstants.JJTPARENTHESEDINSERT,
                     CCJSqlParserTreeConstants.JJTPARENTHESEDUPDATE, CCJSqlParserTreeConstants.JJTPARENTHESEDDELETE -> true;
                default -> false;
            };
            if (unsupportedQuery) {
                hasUnsupportedQuery = true;
                nested = true;
            }
            if (nodeType == CCJSqlParserTreeConstants.JJTPARENTHESEDSELECT) {
                nested = true;
                // 5.4 的模型 AST 指针可能指向 PrimaryExpression，按同一子查询对象核对覆盖。
                subqueries.add((ParenthesedSelect) node.jjtGetValue());
            } else if (nodeType == CCJSqlParserTreeConstants.JJTWITHITEM) {
                nested = true;
                hasWith = true;
            }
            // 表名 finder 会跳过部分表达式，并将同名 CTE 的物理表一并排除。
            if (node.jjtGetValue() instanceof PlainSelect query) {
                collectFromItem(query.getFromItem());
                if (query.getJoins() != null) {
                    query.getJoins().forEach(join -> collectFromItem(join.getRightItem()));
                }
            }
        }

        private void collectFromItem(@Nullable FromItem item) {
            if (item instanceof Table table) {
                tableNames.add(table.getFullyQualifiedName());
            } else if (item instanceof ParenthesedFromItem parenthesis) {
                collectFromItem(parenthesis.getFromItem());
                if (parenthesis.getJoins() != null) {
                    parenthesis.getJoins().forEach(join -> collectFromItem(join.getRightItem()));
                }
            }
        }
    }
}
