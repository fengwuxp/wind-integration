package com.wind.mybatis.plugin;

import com.mybatisflex.annotation.Column;
import com.mybatisflex.annotation.Id;
import com.mybatisflex.annotation.Table;
import com.mybatisflex.core.BaseMapper;
import com.mybatisflex.core.FlexConsts;
import com.mybatisflex.core.datasource.FlexDataSource;
import com.mybatisflex.core.mybatis.FlexConfiguration;
import com.mybatisflex.core.mybatis.FlexSqlSessionFactoryBuilder;
import com.mybatisflex.core.query.QueryWrapper;
import com.mybatisflex.core.query.SelectQueryColumn;
import com.mybatisflex.core.paginate.Page;
import com.mybatisflex.core.query.QueryColumn;
import com.wind.integration.core.context.DataIsolationQueryIgnoreHolder;
import com.wind.integration.core.model.TenantIsolationObject;
import com.wind.mybatis.isolation.DataIsolationScope;
import com.wind.mybatis.isolation.DataIsolationStrategy.Condition;
import com.wind.mybatis.isolation.DataIsolationStrategy.EntityMetadata;
import com.wind.mybatis.isolation.DataIsolationStrategy.FieldRule;
import com.wind.mybatis.isolation.DataIsolationStrategy.QueryContext;
import com.wind.mybatis.isolation.FieldDataIsolationStrategy;
import com.wind.mybatis.isolation.FieldDataIsolationStrategy.ConditionGroup;
import com.wind.mybatis.isolation.FieldDataIsolationStrategy.EntityGroupRule;
import com.wind.mybatis.isolation.FieldDataIsolationStrategy.FieldCondition;
import lombok.Getter;
import lombok.Setter;
import org.apache.ibatis.annotations.CacheNamespace;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.exceptions.PersistenceException;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static com.wind.integration.core.enums.DataIsolationDimensions.TENANT;
import static com.mybatisflex.core.query.QueryMethods.distinct;
import static com.mybatisflex.core.query.QueryMethods.exists;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 通过真实 H2 和 Flex 查询验证字段分组、独立边界、关系与缓存，不模拟权限政策。
 *
 * @author wuxp
 * @since 2026-11-20
 */
class FieldDataIsolationStrategyGroupedIntegrationTests {

    private static final AtomicInteger DATABASE_SEQUENCE = new AtomicInteger();

    private static final Set<String> PROPERTIES = Set.of("id", "tenantId", "workspaceId", "owner", "groupId", "code");

    private DataSource source;

    private List<ConditionGroup> groups;

    @BeforeEach
    void setUp() throws Exception {
        source = new UnpooledDataSource("org.h2.Driver", "jdbc:h2:mem:field_groups_" + DATABASE_SEQUENCE.incrementAndGet()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE grouped_record(id BIGINT PRIMARY KEY,tenant_id BIGINT,workspace_id BIGINT,owner_key VARCHAR(40),group_id BIGINT,code VARCHAR(40),active BOOLEAN)");
            statement.execute("INSERT INTO grouped_record VALUES (1,10,100,'alice',100,'001',TRUE),(2,10,100,'bob',200,'1',TRUE),"
                    + "(3,20,200,'alice',300,'001',TRUE),(4,10,200,'alice',200,'001',TRUE),(5,20,100,'bob',100,'001',TRUE),"
                    + "(6,10,100,NULL,NULL,'001',TRUE),(7,10,100,'alice',100,'001',FALSE)");
            statement.execute("CREATE TABLE grouped_link(id BIGINT PRIMARY KEY,root_id BIGINT,tenant_id BIGINT,group_id BIGINT)");
            statement.execute("INSERT INTO grouped_link VALUES (1,1,10,100),(2,1,20,200),(3,2,10,200),(4,3,20,200)");
        }
        groups = List.of(group(values("owner", "alice")));
    }

    @Test
    void testCompleteGroupsPreservePairsAndIndependentHardBoundary() throws Exception {
        groups = List.of(group(values("tenantId", 10L), values("workspaceId", 100L), values("owner", "alice")),
                group(values("tenantId", 20L), values("workspaceId", 200L), values("owner", "alice")));
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            assertEquals(List.of(1L), mapper.ids());
            DataIsolationQueryIgnoreHolder.callIgnoring(() -> {
                assertEquals(List.of(1L, 3L), mapper.ids());
                assertEquals(List.of(1L, 1L, 3L, 3L), mapper.unionIds());
                return null;
            }, TENANT);
            assertEquals(List.of(1L), mapper.ids());
        }
    }

    @Test
    void testRepeatedPropertyWithinAGroupIsIntersection() {
        groups = List.of(group(values("id", 1L, 2L), values("id", 2L, 4L)));
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            assertEquals(List.of(2L), mapper.ids());
            groups = List.of(group(values("id", 1L), values("id", 2L)));
            assertEquals(List.of(), mapper.ids());
        }
    }

    @Test
    void testEmptyGroupsEmptyValuesAndExplicitUnrestrictedRemainDistinct() {
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            groups = List.of();
            assertEquals(List.of(), mapper.ids());
            assertEquals(0L, mapper.countRows());
            groups = List.of(group(values("id")));
            assertEquals(List.of(), mapper.ids());
            groups = List.of(ConditionGroup.unrestricted());
            assertEquals(List.of(1L, 2L, 4L, 6L), mapper.ids());
            groups = List.of(group(FieldCondition.isNotNull("owner")));
            assertEquals(List.of(1L, 2L, 4L), mapper.ids());
        }
    }

    @Test
    void testListCountAggregatePaginationAndUnionUseTheSameGroups() {
        groups = List.of(group(values("id", 1L)), group(values("groupId", "200")));
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            assertEquals(List.of(1L, 2L, 4L), mapper.ids());
            assertEquals(3L, mapper.countRows());
            assertEquals(7L, mapper.sumIds());
            var page = mapper.paginate(2, 1, QueryWrapper.create().orderBy("id"));
            assertEquals(3L, page.getTotalRow());
            assertEquals(List.of(2L), page.getRecords().stream().map(Record::getId).toList());
            assertEquals(List.of(1L, 1L, 2L, 2L, 4L, 4L), mapper.unionIds());
        }
    }

    @Test
    void testCanonicalStringConversionPreservesReferenceIdentity() {
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            groups = List.of(group(values("id", "001")));
            assertRejected(mapper::ids, "reference");
            groups = List.of(group(values("id", "1")));
            assertEquals(List.of(1L), mapper.ids());
            groups = List.of(group(values("id", 1L)));
            assertEquals(List.of(1L), mapper.ids());
            groups = List.of(group(values("id", 1)));
            assertRejected(mapper::ids, "type");
            groups = List.of(group(values("code", "001")));
            assertEquals(List.of(1L, 4L, 6L), mapper.ids());
            groups = List.of(group(values("code", "1")));
            assertEquals(List.of(2L), mapper.ids());
            groups = List.of(group(values("owner", "alice' OR 1=1 --")));
            assertEquals(List.of(), mapper.ids());
        }
    }

    @Test
    void testFieldConditionDistinguishesEmptyValuesFromNonNullMatch() {
        QueryContext context = new QueryContext("record.ids", "grouped_record", "d",
                new EntityMetadata(Record.class, Map.of("owner", "owner_key")));
        FieldCondition empty = values("owner");
        FieldCondition present = FieldCondition.isNotNull("owner");
        assertEquals(values("owner"), empty);
        assertEquals(values("owner").hashCode(), empty.hashCode());
        assertNotEquals(empty, present);
        assertEquals("owner", present.property());
        assertEquals(List.of(), present.values());
        assertEquals(Condition.of("1 = 0"), empty.toCondition(context));
        assertEquals(Condition.of("d.owner_key IS NOT NULL"), present.toCondition(context));
        assertEquals(Condition.of("d.owner_key IN (?, ?)", "bob", "alice"), values("owner", "bob", "alice").toCondition(context));
    }

    @Test
    void testUnrestrictedGroupAndEmptyUnionHaveOppositeMeanings() {
        QueryContext context = new QueryContext("record.ids", "grouped_record", "d",
                new EntityMetadata(Record.class, Map.of("id", "id")));
        Set<String> properties = Set.of("id");
        ConditionGroup unrestricted = ConditionGroup.unrestricted();
        assertTrue(unrestricted.isUnrestricted());
        assertFalse(group(values("id")).isUnrestricted());
        assertFalse(new ConditionGroup(List.of(), List.of(query -> Condition.of("1 = 0"))).isUnrestricted());
        assertEquals(Condition.of("1 = 1"), unrestricted.toCondition(context, properties));
        assertEquals(Condition.of("1 = 0"), ConditionGroup.anyOf(context, properties, List.of()));
    }

    @Test
    void testUnrestrictedSkipsOnlyResolvedPredicateAfterSiblingValidation() {
        QueryContext context = new QueryContext("record.ids", "grouped_record", "d",
                new EntityMetadata(Record.class, Map.of("id", "id")));
        Set<String> properties = Set.of("id");
        EntityGroupRule groupRule = new EntityGroupRule(Record.class, properties, () -> groups);
        FieldDataIsolationStrategy original = FieldDataIsolationStrategy.grouped(List.of(groupRule));
        FieldDataIsolationStrategy fields = original.withOrder(10);
        assertEquals(0, original.getOrder());
        assertEquals(10, fields.getOrder());
        groups = List.of(ConditionGroup.unrestricted());
        assertEquals(Condition.of("((1 = 1))"), ConditionGroup.anyOf(context, properties, groups));
        assertEquals(List.of(), fields.resolve(context));

        groups = List.of(group(values("id", 1L)), ConditionGroup.unrestricted());
        assertEquals(List.of(), fields.resolve(context));
        groups = List.of(ConditionGroup.unrestricted(), group(values("unknown", 1L)));
        assertThrows(IllegalArgumentException.class, () -> fields.resolve(context));
    }

    @Test
    void testGroupedFieldInLimitEvenWithUnrestrictedSibling() {
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            groups = List.of(group(FieldCondition.ofValues("id", Collections.nCopies(1000, 1L))));
            assertEquals(List.of(1L), mapper.ids());
            groups = List.of(ConditionGroup.unrestricted(), group(FieldCondition.ofValues("id", Collections.nCopies(1001, 1L))));
            assertRejected(mapper::ids, "Isolation IN clause exceeds maximum parameter limit (1000): id");
        }
    }

    @Test
    void testUnrestrictedOrEmptyBranchCannotHideUnknownFieldsAndSourceFailures() {
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            groups = List.of(ConditionGroup.unrestricted(), group(values("active", true)));
            assertRejected(mapper::ids, "registered");
            groups = List.of(group(values("id"), values("unknown", 1L)));
            assertRejected(mapper::ids, "registered");
            groups = null;
            assertRejected(mapper::ids, "groups");
        }
        try (SqlSession session = factory(strategy(() -> { throw new IllegalStateException("source unavailable"); })).openSession()) {
            assertRejected(session.getMapper(RecordMapper.class)::ids, "source unavailable");
        }
    }

    @Test
    void testRelationUsesOneWitnessAndKeepsInnerBaseRulesWithoutIndependentGroups() {
        groups = List.of(new ConditionGroup(List.of(), List.of(query -> {
            String alias = "r".equals(query.qualifier()) ? "relation_row" : "r";
            return Condition.of("EXISTS (SELECT 1 FROM grouped_link " + alias + " WHERE " + alias + ".root_id = "
                    + query.column("id") + " AND " + alias + ".tenant_id = ? AND " + alias + ".group_id = ?)", 10L, 200L);
        })));
        EntityGroupRule linkRule = new EntityGroupRule(Link.class, Set.of("id"), () -> {
            throw new IllegalStateException("inner resource groups must not be evaluated");
        });
        List<FieldRule> base = new ArrayList<>(baseRules());
        base.add(new FieldRule(Link.class, "tenantId", () -> DataIsolationScope.of(10L)));
        FieldDataIsolationStrategy strategy = FieldDataIsolationStrategy.grouped(base,
                List.of(new EntityGroupRule(Record.class, PROPERTIES, () -> groups), linkRule));
        try (SqlSession session = factory(strategy, LinkMapper.class).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            assertEquals(List.of(2L), mapper.ids());
            assertEquals(1L, mapper.countRows());
            assertEquals(List.of(2L, 2L), mapper.unionIds());
            assertThrows(PersistenceException.class, () -> session.getMapper(LinkMapper.class).selectListByQuery(QueryWrapper.create()));
        }
    }

    /**
     * 记录 1 和 5 分属租户 10 和 20，组号均为 100，只有租户 10 存在排除关系。
     * 排除范围确认为空时保留两条记录，必要范围缺失时必须拒绝整次查询。
     */
    @Test
    void testNegativeRelationRequiresSameTenantAndKnownScope() {
        DataIsolationScope tenants = DataIsolationScope.ofValues(List.of(10L, 20L));
        var exclusionTenants = new AtomicReference<>(tenants);
        List<FieldRule> base = List.of(
                new FieldRule(Record.class, "tenantId", () -> tenants),
                new FieldRule(Record.class, "active", () -> DataIsolationScope.of(true)),
                new FieldRule(Link.class, "tenantId", exclusionTenants::get));
        ConditionGroup allowed = new ConditionGroup(List.of(values("groupId", 100L)), List.of(query ->
                Condition.of("NOT EXISTS (SELECT 1 FROM grouped_link l WHERE l.group_id = " + query.column("groupId")
                        + " AND l.tenant_id = " + query.column("tenantId") + ")")));
        EntityGroupRule groupRule = new EntityGroupRule(Record.class, PROPERTIES, () -> List.of(allowed));

        try (SqlSession session = factory(FieldDataIsolationStrategy.grouped(base, List.of(groupRule)), LinkMapper.class).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            assertEquals(List.of(5L), mapper.ids());
            assertEquals(1L, mapper.countRows());
            exclusionTenants.set(DataIsolationScope.ofValues(List.of()));
            assertEquals(List.of(1L, 5L), mapper.ids());
            exclusionTenants.set(null);
            assertRejected(mapper::ids, "Missing isolation scope");
        }
    }

    @Test
    void testNullTrustedConditionRejectsRatherThanDroppingItsBranch() {
        groups = List.of(group(values("id", 1L)), new ConditionGroup(List.of(), List.of(query -> null)));
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            assertRejected(session.getMapper(RecordMapper.class)::ids, "condition");
        }
    }

    @Test
    void testChangedGroupsSeparateLocalAndSecondLevelCacheRows() {
        SqlSessionFactory factory = factory(strategy(() -> groups));
        try (SqlSession session = factory.openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            assertEquals(List.of(1L, 4L), mapper.ids());
            groups = List.of(group(values("owner", "bob")));
            assertEquals(List.of(2L), mapper.ids());
            session.commit();
        }
        groups = List.of(group(values("owner", "alice")));
        try (SqlSession session = factory.openSession()) {
            assertEquals(List.of(1L, 4L), session.getMapper(RecordMapper.class).ids());
        }
    }

    @Test
    void testGroupedOnlyMappingsCannotHideSameTableEntityConflicts() {
        EntityGroupRule first = new EntityGroupRule(Record.class, Set.of("id"), () -> List.of(group(values("id", 1L))));
        EntityGroupRule second = new EntityGroupRule(OtherRecord.class, Set.of("id"), () -> List.of(group(values("id", 2L))));
        FieldDataIsolationStrategy grouped = FieldDataIsolationStrategy.grouped(List.of(first, second));
        try (SqlSession session = factory(grouped, OtherMapper.class).openSession()) {
            assertRejected(session.getMapper(RecordMapper.class)::ids, "Conflicting isolation mappings");
        }
    }

    @Test
    void testStaticValidationDoesNotReadGroupsAndRejectsUnknownMappedProperty() {
        FieldDataIsolationStrategy valid = strategy(() -> { throw new AssertionError("metadata must not read groups"); });
        SqlSessionFactory validFactory = factory(valid);
        DataIsolationQueryInterceptor validInterceptor = (DataIsolationQueryInterceptor) validFactory.getConfiguration().getInterceptors().getFirst();
        validInterceptor.validate(validFactory.getConfiguration(), Record.class);
        FieldDataIsolationStrategy invalid = FieldDataIsolationStrategy.grouped(
                List.of(new EntityGroupRule(Record.class, Set.of("missing"), List::of)));
        SqlSessionFactory invalidFactory = factory(invalid);
        DataIsolationQueryInterceptor invalidInterceptor = (DataIsolationQueryInterceptor) invalidFactory.getConfiguration().getInterceptors().getFirst();
        assertThrows(IllegalArgumentException.class, () -> invalidInterceptor.validate(invalidFactory.getConfiguration(), Record.class));
    }

    /**
     * NULL 不命中只读范围；对完整范围取补集时，未赋值记录应仍可命中原可写范围。
     */
    @Test
    void testConditionComplementTreatsNullAsUnmatchedAndKeepsBaseRules() {
        ConditionGroup readonly = group(values("owner", "alice"));
        groups = List.of(new ConditionGroup(List.of(), List.of(query ->
                readonly.toCondition(query, PROPERTIES).not())));
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            assertEquals(List.of(2L, 6L), mapper.ids());
            assertEquals(2L, mapper.countRows());
            assertEquals(List.of(6L), mapper.paginate(2, 1, QueryWrapper.create().orderBy("id"))
                    .getRecords().stream().map(Record::getId).toList());
            assertEquals(6L, mapper.selectOneById(6L).getId());
            assertNull(mapper.selectOneById(1L));
            assertNull(mapper.selectOneById(3L));
        }
    }

    @Test
    void testAndOrCompositionPreservesParameterOrderAndOriginalGroupMeaning() {
        groups = List.of(new ConditionGroup(List.of(), List.of(query -> {
            Condition first = group(values("id", 1L)).toCondition(query, PROPERTIES);
            Condition second = group(values("groupId", "200")).toCondition(query, PROPERTIES);
            Condition readonly = group(values("owner", "alice")).toCondition(query, PROPERTIES);
            return first.or(second).and(readonly.not());
        })));
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            assertEquals(List.of(2L), session.getMapper(RecordMapper.class).ids());
        }
    }

    @Test
    void testComplementOfTrueFalseAndUnknownHasTwoValuedResults() {
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            groups = List.of(new ConditionGroup(List.of(), List.of(query -> Condition.of("1 = 1").not())));
            assertEquals(List.of(), mapper.ids());
            groups = List.of(new ConditionGroup(List.of(), List.of(query -> Condition.of("1 = 0").not())));
            assertEquals(List.of(1L, 2L, 4L, 6L), mapper.ids());
            groups = List.of(new ConditionGroup(List.of(), List.of(query -> Condition.of("NULL = ?", "unassigned").not())));
            assertEquals(List.of(1L, 2L, 4L, 6L), mapper.ids());
        }
    }

    @Test
    void testCompiledGroupStillRejectsBadFieldsAndBrokenSourcesBeforeSql() {
        groups = List.of(new ConditionGroup(List.of(), List.of(query -> Condition.of("1 = 1").or(
                group(values("unknown", 1L)).toCondition(query, PROPERTIES)))));
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            assertRejected(mapper::ids, "registered");
            groups = List.of(new ConditionGroup(List.of(), List.of(query -> {
                ConditionGroup broken = new ConditionGroup(List.of(), List.of(target -> {
                    throw new IllegalStateException("write condition source unavailable");
                }));
                return Condition.of("1 = 1").or(broken.toCondition(query, PROPERTIES));
            })));
            assertRejected(mapper::ids, "write condition source unavailable");
        }
    }

    /** 目标 ID 必须与整个授权并集取交，不能跨分组拼接工作空间和归属人，租户边界始终生效。 */
    @Test
    void testTargetIdsIntersectCompleteGroupsWithinTenant() {
        groups = List.of(ConditionGroup.unrestricted());
        ConditionGroup targets = group(values("id", 1L, 2L, 3L, 5L));
        List<ConditionGroup> granted = List.of(
                group(values("workspaceId", "100"), values("owner", "bob")),
                group(values("workspaceId", "200"), values("owner", "alice")));
        QueryWrapper query = DataIsolationQueryInterceptor.addCondition(QueryWrapper.create(), Record.class, context ->
                targets.toCondition(context, Set.of("id"))
                        .and(ConditionGroup.anyOf(context, PROPERTIES, granted)));
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            assertEquals(List.of(2L), mapper.selectListByQuery(query).stream().map(Record::getId).toList());
            assertEquals(1L, mapper.selectCountByQuery(query.clone()));
            assertEquals(List.of(2L, 2L), mapper.unionWithCondition(query.clone()));
        }
    }

    @Test
    void testQueryConditionNarrowsExistingReadGroupsAndDoesNotLeakToAnotherQuery() {
        groups = List.of(group(values("owner", "alice")));
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            QueryWrapper narrowed = DataIsolationQueryInterceptor.addCondition(QueryWrapper.create().orderBy("id"), Record.class,
                    context -> Condition.of(context.column("id") + " = ?", 4L));
            assertEquals(List.of(4L), mapper.selectListByQuery(narrowed).stream().map(Record::getId).toList());
            QueryWrapper count = DataIsolationQueryInterceptor.addCondition(QueryWrapper.create(), Record.class,
                    context -> Condition.of(context.column("id") + " = ?", 4L));
            assertEquals(1L, mapper.selectCountByQuery(count));
            QueryWrapper outsideRead = DataIsolationQueryInterceptor.addCondition(QueryWrapper.create(), Record.class,
                    context -> Condition.of(context.column("id") + " = ?", 2L));
            assertEquals(0L, mapper.selectCountByQuery(outsideRead));
            QueryWrapper outsideTenant = DataIsolationQueryInterceptor.addCondition(QueryWrapper.create(), Record.class,
                    context -> Condition.of(context.column("id") + " = ?", 3L));
            assertEquals(0L, mapper.selectCountByQuery(outsideTenant));
            assertEquals(List.of(1L, 4L), mapper.selectListByQuery(QueryWrapper.create().orderBy("id"))
                    .stream().map(Record::getId).toList());
        }
    }

    @Test
    void testRepeatedQueryConditionsIntersectAndPreservePagination() {
        groups = List.of(ConditionGroup.unrestricted());
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            QueryWrapper selected = QueryWrapper.create().orderBy("id");
            DataIsolationQueryInterceptor.addCondition(selected, Record.class,
                    context -> Condition.of(context.column("id") + " IN (?, ?, ?)", 1L, 2L, 4L));
            DataIsolationQueryInterceptor.addCondition(selected, Record.class,
                    context -> Condition.of(context.column("owner") + " = ?", "alice"));
            var page = mapper.paginate(2, 1, selected.clone());
            assertEquals(2L, page.getTotalRow());
            assertEquals(List.of(4L), page.getRecords().stream().map(Record::getId).toList());
            Page<Record> rawCountPage = new Page<>(2, 1);
            rawCountPage.setOptimizeCountQuery(false);
            mapper.paginate(rawCountPage, selected.clone());
            assertEquals(2L, rawCountPage.getTotalRow());
            assertEquals(List.of(4L), rawCountPage.getRecords().stream().map(Record::getId).toList());
        }
    }

    @Test
    void testQueryConditionForAnotherEntityOrFailedSourceRejectsQuery() {
        try (SqlSession session = factory(strategy(() -> groups), LinkMapper.class).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            QueryWrapper wrongEntity = DataIsolationQueryInterceptor.addCondition(QueryWrapper.create(), Link.class,
                    context -> Condition.of(context.column("id") + " = ?", 1L));
            assertThrows(PersistenceException.class, () -> mapper.selectCountByQuery(wrongEntity));
            QueryWrapper failed = DataIsolationQueryInterceptor.addCondition(QueryWrapper.create(), Record.class,
                    context -> { throw new IllegalStateException("query condition unavailable"); });
            assertRejected(() -> mapper.selectCountByQuery(failed), "query condition unavailable");
            assertEquals(List.of(1L, 4L), mapper.ids());
        }
    }

    @Test
    void testQueryConditionOnUnmanagedEntityIsNotSkippedByStatementCache() {
        try (SqlSession session = factory(strategy(() -> groups), LinkMapper.class).openSession()) {
            LinkMapper mapper = session.getMapper(LinkMapper.class);
            assertEquals(List.of(1L, 2L, 3L, 4L), mapper.selectListByQuery(QueryWrapper.create().orderBy("id"))
                    .stream().map(Link::getId).toList());
            QueryWrapper narrowed = DataIsolationQueryInterceptor.addCondition(QueryWrapper.create().orderBy("id"), Link.class,
                    context -> Condition.of(context.column("rootId") + " = ?", 1L));
            assertEquals(List.of(1L, 2L), mapper.selectListByQuery(narrowed).stream().map(Link::getId).toList());
            QueryWrapper denied = DataIsolationQueryInterceptor.addCondition(QueryWrapper.create().orderBy("id"), Link.class,
                    context -> Condition.of("1 = 0"));
            assertEquals(List.of(), mapper.selectListByQuery(denied));
            assertEquals(4L, mapper.selectCountByQuery(QueryWrapper.create()));
        }
    }

    @Test
    void testAdditionalNegativeRelationStillReceivesInnerBoundaries() {
        groups = List.of(ConditionGroup.unrestricted());
        List<FieldRule> base = new ArrayList<>(baseRules());
        base.add(new FieldRule(Link.class, "tenantId", () -> DataIsolationScope.of(10L)));
        FieldDataIsolationStrategy fields = FieldDataIsolationStrategy.grouped(base,
                List.of(new EntityGroupRule(Record.class, PROPERTIES, () -> groups),
                        new EntityGroupRule(Link.class, Set.of("id"), () -> {
                            throw new IllegalStateException("independent inner groups must not run");
                        })));
        try (SqlSession session = factory(fields, LinkMapper.class).openSession()) {
            QueryWrapper query = DataIsolationQueryInterceptor.addCondition(QueryWrapper.create().orderBy("id"), Record.class,
                    context -> Condition.of("EXISTS (SELECT 1 FROM grouped_link l WHERE l.root_id = "
                            + context.column("id") + " AND l.group_id = ?)", 200L).not());
            assertEquals(List.of(1L, 4L, 6L), session.getMapper(RecordMapper.class).selectListByQuery(query)
                    .stream().map(Record::getId).toList());
        }
    }

    @Test
    void testOneQueryConditionAppliesToEveryMatchingUnionLeaf() {
        groups = List.of(ConditionGroup.unrestricted());
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            QueryWrapper query = DataIsolationQueryInterceptor.addCondition(QueryWrapper.create(), Record.class,
                    context -> Condition.of(context.column("owner") + " = ?", "bob"));
            assertEquals(List.of(2L, 2L), mapper.unionWithCondition(query));
            assertEquals(List.of(1L, 1L, 2L, 2L, 4L, 4L, 6L, 6L), mapper.unionIds());
        }
    }

    @Test
    void testDistinctCountAndPaginationRetainQueryConditionAfterFlexWrapping() {
        groups = List.of(ConditionGroup.unrestricted());
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            QueryWrapper query = DataIsolationQueryInterceptor.addCondition(QueryWrapper.create().select(distinct(new QueryColumn("owner_key"))), Record.class,
                    context -> Condition.of(context.column("id") + " = ?", 2L));
            assertEquals(1L, mapper.selectCountByQuery(query));
            var page = mapper.paginate(1, 1, query);
            assertEquals(1L, page.getTotalRow());
            assertEquals(List.of("bob"), page.getRecords().stream().map(Record::getOwner).toList());
        }
    }

    @Test
    void testCustomWrapperRejectsAttachedConditionsIncludingChildren() {
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            RecordMapper mapper = session.getMapper(RecordMapper.class);
            QueryWrapper plain = QueryWrapper.create();
            assertEquals(List.of(1L, 4L), mapper.customIds(plain));

            QueryWrapper filtered = DataIsolationQueryInterceptor.addCondition(QueryWrapper.create(), Record.class,
                    context -> Condition.of("1 = 0"));
            String reason = "Query isolation conditions must be bound via QueryWrapper or FlexConsts.QUERY";
            assertRejected(() -> mapper.customIds(filtered), reason);
            assertRejected(() -> mapper.customIds(QueryWrapper.create().unionAll(filtered)), reason);
            assertRejected(() -> mapper.customIds(QueryWrapper.create().from(filtered)), reason);
            assertRejected(() -> mapper.customIds(QueryWrapper.create().select(new SelectQueryColumn(filtered))), reason);
            assertRejected(() -> mapper.customIds(QueryWrapper.create().join(Link.class).on(exists(filtered))), reason);
            assertRejected(() -> mapper.mixedIds(plain, filtered), reason);
            assertEquals(List.of(), mapper.mixedIds(filtered, plain));
        }
    }

    @Test
    void testConditionAttachedOnlyToUnionBranchIsRejectedRatherThanDiscarded() {
        groups = List.of(ConditionGroup.unrestricted());
        try (SqlSession session = factory(strategy(() -> groups)).openSession()) {
            QueryWrapper branch = DataIsolationQueryInterceptor.addCondition(QueryWrapper.create().select("id").from(Record.class), Record.class,
                    context -> Condition.of(context.column("id") + " = ?", 2L));
            QueryWrapper query = QueryWrapper.create().select("id").from(Record.class).unionAll(branch);
            assertThrows(PersistenceException.class, () -> session.getMapper(RecordMapper.class).selectObjectListByQuery(query));
        }
    }

    private FieldDataIsolationStrategy strategy(Supplier<List<ConditionGroup>> supplier) {
        return FieldDataIsolationStrategy.grouped(baseRules(), List.of(new EntityGroupRule(Record.class, PROPERTIES, supplier)));
    }

    private List<FieldRule> baseRules() {
        return List.of(new FieldRule(Record.class, "tenantId", () -> DataIsolationScope.of(10L), TENANT),
                new FieldRule(Record.class, "active", () -> DataIsolationScope.of(true)));
    }

    private SqlSessionFactory factory(FieldDataIsolationStrategy fields, Class<?>... extraMappers) {
        FlexConfiguration configuration = new FlexConfiguration(new Environment("field-groups", new JdbcTransactionFactory(),
                new FlexDataSource("default", source, false)));
        configuration.addInterceptor(new DataIsolationQueryInterceptor(List.of(fields)));
        configuration.addMapper(RecordMapper.class);
        for (Class<?> mapper : extraMappers) {
            configuration.addMapper(mapper);
        }
        return new FlexSqlSessionFactoryBuilder().build(configuration);
    }

    private static ConditionGroup group(FieldCondition... fields) {
        return new ConditionGroup(List.of(fields), List.of());
    }

    private static FieldCondition values(String property, Object... values) {
        return FieldCondition.ofValues(property, List.of(values));
    }

    private static void assertRejected(Runnable query, String diagnostic) {
        PersistenceException failure = assertThrows(PersistenceException.class, query::run);
        StringBuilder messages = new StringBuilder();
        for (Throwable current = failure; current != null; current = current.getCause()) {
            messages.append(current.getMessage());
        }
        assertTrue(messages.toString().contains(diagnostic), messages::toString);
    }

    @Getter
    @Setter
    @Table("grouped_record")
    static class Record implements TenantIsolationObject<Long> {
        @Id
        private Long id;
        private Long tenantId;
        private Long workspaceId;
        @Column("owner_key")
        private String owner;
        private Long groupId;
        private String code;
        private boolean active;
    }

    @Getter
    @Setter
    @Table("grouped_record")
    static class OtherRecord {
        @Id
        private Long id;
    }

    @Getter
    @Setter
    @Table("grouped_link")
    static class Link {
        @Id
        private Long id;
        private Long rootId;
        private Long tenantId;
        private Long groupId;
    }

    @CacheNamespace(readWrite = false)
    interface RecordMapper extends BaseMapper<Record> {
        @Select("SELECT d.id FROM grouped_record d ORDER BY d.id")
        List<Long> ids();

        @Select("SELECT d.id FROM grouped_record d ORDER BY d.id")
        List<Long> customIds(@Param("custom") QueryWrapper custom);

        @Select("SELECT d.id FROM grouped_record d ORDER BY d.id")
        List<Long> mixedIds(@Param(FlexConsts.QUERY) QueryWrapper query, @Param("custom") QueryWrapper custom);

        @Select("SELECT d.id FROM grouped_record d UNION ALL SELECT r.id FROM grouped_record r ORDER BY id")
        List<Long> unionIds();

        @Select("SELECT d.id FROM grouped_record d UNION ALL SELECT r.id FROM grouped_record r ORDER BY id")
        List<Long> unionWithCondition(@Param(FlexConsts.QUERY) QueryWrapper query);

        @Select("SELECT COUNT(*) FROM grouped_record d")
        long countRows();

        @Select("SELECT COALESCE(SUM(d.id),0) FROM grouped_record d")
        long sumIds();
    }

    interface LinkMapper extends BaseMapper<Link> {
    }

    interface OtherMapper extends BaseMapper<OtherRecord> {
    }
}
