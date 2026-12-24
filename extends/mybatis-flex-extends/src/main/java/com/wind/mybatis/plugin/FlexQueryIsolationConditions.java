package com.wind.mybatis.plugin;

import com.mybatisflex.core.FlexConsts;
import com.mybatisflex.core.query.CPI;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.query.SelectQueryColumn;
import com.mybatisflex.core.query.SelectQueryTable;
import com.mybatisflex.core.query.WithSelectDetail;
import com.wind.mybatis.isolation.DataIsolationStrategy.Condition;
import com.wind.mybatis.isolation.DataIsolationStrategy.QueryContext;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * 在 Flex 查询树中保存并收集根查询的附加隔离条件。仅允许单一 FROM 派生包装传递根条件。
 *
 * @author wuxp
 * @since 2026-12-24
 */
@NullMarked
final class FlexQueryIsolationConditions {

    private static final String ADDITIONAL_CONDITIONS_KEY = DataIsolationQueryInterceptor.class.getName() + ".conditions";

    private FlexQueryIsolationConditions() {
        throw new AssertionError();
    }

    static QueryWrapper addCondition(QueryWrapper wrapper, Class<?> entityType, Function<QueryContext, Condition> condition) {
        Map<Class<?>, List<Function<QueryContext, Condition>>> copied = new LinkedHashMap<>(conditionsOf(wrapper));
        List<Function<QueryContext, Condition>> conditions = new ArrayList<>(copied.getOrDefault(entityType, List.of()));
        conditions.add(condition);
        copied.put(entityType, List.copyOf(conditions));
        CPI.putContext(wrapper, ADDITIONAL_CONDITIONS_KEY, new AdditionalConditions(Map.copyOf(copied)));
        return wrapper;
    }

    static Map<Class<?>, List<Function<QueryContext, Condition>>> additionalConditions(@Nullable Object parameter) {
        if (parameter instanceof QueryWrapper query) {
            return collectAdditionalConditions(query);
        }
        if (!(parameter instanceof Map<?, ?> parameters)) {
            return Map.of();
        }
        // MyBatis ParamMap 缺键时 get 会抛错，同一对象可同时以参数名和 paramN 出现。
        Object root = parameters.containsKey(FlexConsts.QUERY) ? parameters.get(FlexConsts.QUERY) : null;
        Set<QueryWrapper> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Object value : parameters.values()) {
            if (value != root && value instanceof QueryWrapper custom) {
                rejectMisplacedConditions(custom, visited, "Query isolation conditions must be bound via QueryWrapper or FlexConsts.QUERY");
            }
        }
        if (root instanceof QueryWrapper query) {
            return collectAdditionalConditions(query);
        }
        return Map.of();
    }

    private static Map<Class<?>, List<Function<QueryContext, Condition>>> collectAdditionalConditions(QueryWrapper query) {
        Map<Class<?>, List<Function<QueryContext, Condition>>> result = new LinkedHashMap<>();
        // 一个对象可同时出现在合法派生包装和其他子查询中，按位置分别去重，避免漏检。
        Set<QueryWrapper> roots = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<QueryWrapper> nested = Collections.newSetFromMap(new IdentityHashMap<>());
        collectAdditionalConditions(query, result, roots, nested);
        return result;
    }

    private static void collectAdditionalConditions(QueryWrapper query, Map<Class<?>, List<Function<QueryContext, Condition>>> result,
                                                    Set<QueryWrapper> roots, Set<QueryWrapper> nested) {
        if (!roots.add(query)) {
            return;
        }
        conditionsOf(query).forEach((entity, conditions) ->
                result.computeIfAbsent(entity, ignored -> new ArrayList<>()).addAll(conditions));
        forEachChild(query, (child, singleFrom) -> {
            if (singleFrom) {
                collectAdditionalConditions(child, result, roots, nested);
            } else {
                rejectMisplacedConditions(child, nested, "Query isolation conditions must be attached to the root query");
            }
        });
    }

    private static void rejectMisplacedConditions(QueryWrapper query, Set<QueryWrapper> visited, String reason) {
        if (!visited.add(query)) {
            return;
        }
        if (CPI.getContext(query, ADDITIONAL_CONDITIONS_KEY) != null) {
            throw new IllegalArgumentException(reason);
        }
        forEachChild(query, (child, singleFrom) -> rejectMisplacedConditions(child, visited, reason));
    }

    private static void forEachChild(QueryWrapper query, BiConsumer<QueryWrapper, Boolean> visit) {
        var tables = CPI.getQueryTables(query);
        var unions = CPI.getUnions(query);
        boolean singleBranch = unions == null || unions.isEmpty();
        QueryWrapper derived = null;
        if (singleBranch && tables != null && tables.size() == 1 && tables.getFirst() instanceof SelectQueryTable source) {
            derived = source.getQueryWrapper();
        }
        // Flex 先返回 FROM，再返回 WHERE 和 HAVING。同一对象在后两处复用时仍须检查错位。
        for (QueryWrapper child : CPI.getChildSelect(query)) {
            visit.accept(child, child == derived);
            derived = null;
        }
        if (unions != null) {
            unions.forEach(union -> visit.accept(union.getQueryWrapper(), false));
        }
        var columns = CPI.getSelectColumns(query);
        if (columns != null) {
            for (var column : columns) {
                if (column instanceof SelectQueryColumn child) {
                    visit.accept(child.getQueryWrapper(), false);
                }
            }
        }
        var joins = CPI.getJoins(query);
        if (joins != null) {
            for (var join : joins) {
                if (CPI.getJoinQueryTable(join) instanceof SelectQueryTable child) {
                    visit.accept(child.getQueryWrapper(), false);
                }
                // Flex 的 getChildSelect 不遍历 ON，借用条件遍历能力提取其中的子查询。
                var on = CPI.getJoinQueryCondition(join);
                if (on != null) {
                    QueryWrapper conditions = QueryWrapper.create();
                    CPI.setWhereQueryCondition(conditions, on);
                    for (QueryWrapper child : CPI.getChildSelect(conditions)) {
                        visit.accept(child, false);
                    }
                }
            }
        }
        var with = CPI.getWith(query);
        if (with != null && with.getWithItems() != null) {
            for (var item : with.getWithItems()) {
                if (item.getWithDetail() instanceof WithSelectDetail child) {
                    visit.accept(child.getQueryWrapper(), false);
                }
            }
        }
    }

    private static Map<Class<?>, List<Function<QueryContext, Condition>>> conditionsOf(QueryWrapper wrapper) {
        Object value = CPI.getContext(wrapper, ADDITIONAL_CONDITIONS_KEY);
        if (value == null) {
            return Map.of();
        }
        if (!(value instanceof AdditionalConditions conditions)) {
            throw new IllegalArgumentException("Invalid query isolation conditions");
        }
        return conditions.byEntity();
    }

    /**
     * 将可信构造函数与精确实体一起保存在查询中，普通 Map 或字符串不能充当附加条件。
     *
     * @param byEntity 每个实体的不可变条件集合
     * @author wuxp
     * @since 2026-12-04
     */
    private record AdditionalConditions(Map<Class<?>, List<Function<QueryContext, Condition>>> byEntity) {
    }
}
