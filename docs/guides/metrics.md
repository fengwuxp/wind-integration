# 指标定义、查询与计算

“客户 C-17 在 9 月的美元卡交易授权通过率是多少？”要回答它，先按授权发生时间统计总笔数和批准笔数，再用批准笔数除以总笔数。如果历史计数已经保存，本次查询还可以只读其后的交易明细。选用哪条取数路线，由宿主应用依据指标修订和已提交数据决定。

## 从业务问题到指标模型

| 概念 | 本例中的含义 | 何时确定 |
| --- | --- | --- |
| 指标定义 | 总笔数、批准笔数各自从交易事实取数，属于 RAW。通过率引用这两个计数的精确修订，属于 DERIVED | 定义并发布口径时 |
| 主体、维度和窗口 | 主体类型为客户，维度为币种，统计时间取授权时间。调用方给出客户 C-17、USD 和 9 月的半开时间范围 | 类型与字段写入定义，具体取值随请求传入 |
| 原始量与最终值 | 两个计数可以跨连续时段相加。分子和分母分别汇总后，才计算目标范围的通过率 | 计数在取数时产生，比率在求值时产生 |
| 物化计划 | 将需要保存的精确 RAW 修订归入同一计划，约定业务键来源、完整保存目标和时间规则 | 准备快照路线时 |
| 快照与水位 | 某个客户、币种、目标版本实际持久化的状态及其覆盖。水位给出下一次增量读取的起点 | 完整保存成功时 |

指标定义使用 schema 6，物化计划使用 schema 4。schemaVersion 标识存储协议格式。业务修订标识具体统计口径，例如“授权总笔数第 1 版”。派生定义固定其直接依赖的修订，宿主保存、发布并检查依赖可读性。这样即使总笔数日后改变口径，历史通过率仍能说明当时采用哪一版。

## 一次查询与一次物化如何配合

1. **定义与发布。** 业务方确定主体、时间字段、维度、统计规则和空值含义。宿主映射真实事实源，检查依赖并选出生效修订。全实时路线可直接使用宿主的事实读取能力。
2. **生成历史快照。** 宿主调度物化任务，枚举计划的完整业务键，读取上次已提交状态。按键查询新增区间的原始量并合并，在同一保存组内提交值、覆盖及版本。
3. **执行查询。** 业务入口校验访问资格。查询服务在同一读取视图内固定定义、精确依赖及各来源的读取路线。实时路线访问事实，快照路线读取已提交记录，分段路线按连续覆盖衔接历史快照和实时部分。
4. **交付结果。** 对每个 RAW 来源核对实际范围、合并原始量，再按依赖和表达式计算最终值。调用方取得实际定义修订、值和覆盖范围，可以把多个指标组装成报表对象。

Wind 提供版本化模型、查询和仓储契约、参数化 SQL 生成、表达式求值与数值归一化。实时仓储按已选 RAW 修订和查询条件返回完整统计字段或 SQL 结果列，快照仓储按业务键读写累计对象及覆盖区间。首次接入时，应用需要实现查询接口 `MetricValueQueryService`，并在使用 Spring 时将实现装配为 Bean。添加依赖和加载定义 JSON 只完成模型准备。应用还负责数据源、权限、生效版本、调度、事务和并发写入。查询消费已提交数据，物化任务成功提交后才推进水位。这两条路径可以独立运行。

公共模块使用 JDK 25。可在仓库根目录运行 `mvn -pl wind-metrics -am test -Dmaven.test.skip=false -DskipTests=false -Dtest.ignore.failure=false -Dmaven.test.failure.ignore=false`，从 Surefire 报告核对模型、计算及公共契约。宿主接入另行验证真实字段映射、查询隔离和保存事务。

<a id="definition-query"></a>

## 定义并查询指标

先定义“某客户、某币种、某段时间内的授权总笔数”。每条事实代表一次授权，按授权发生时间落入窗口。数据源允许同一授权出现多行时，接入方须先确定去重规则，否则直接 COUNT 会放大笔数。

### 写出可独立验证的定义

下面的 schema 6 定义以逻辑事实 VccTransaction 为来源，客户和币种由查询条件传入。SCALAR 指定单值输出，LONG/COUNT 声明基础计数。这些逻辑名称供宿主绑定实际表和列。

```json
{
  "schemaVersion": 6,
  "definition": {
    "code": "VCC_TOTAL_COUNT",
    "revision": 1,
    "valueShape": "SCALAR",
    "subject": {"type": "CUSTOMER", "field": "customerId"},
    "dimensions": ["currency"],
    "parameters": {},
    "valueQuery": {
      "type": "DSL",
      "fact": "VccTransaction",
      "joins": [],
      "time": {"field": "authTime"}
    },
    "value": {
      "valueType": "LONG",
      "measure": {"aggregation": "COUNT"},
      "orElse": {"mode": "ZERO"}
    },
    "fields": {},
    "dependencies": []
  }
}
```

再定义批准笔数时，沿用同一套主体、维度和时间口径，在计数的过滤条件中限定授权状态 APPROVED。通过率定义的 valueQuery 为空，在 dependencies 中为批准笔数和总笔数各登记一组编码与修订。若产品约定「零笔授权时通过率为空」，可以在表达式中先判断分母，同时将结果的 orElse 设为 NULL。

```text
metric('VCC_TOTAL_COUNT', 'value') == 0
    ? null
    : ratio(metric('VCC_APPROVED_COUNT', 'value'), metric('VCC_TOTAL_COUNT', 'value'))
```

批准笔数为零且总笔数为正时，结果为零。零笔授权则返回空，报表可以分别展示这两种情况。ratio 的精度与舍入方式由 DECIMAL 值声明确定。[精确引用测试](../../wind-metrics/src/test/java/com/wind/integration/metrics/spec/MetricVersionReferenceTests.java)

RAW 也可使用 SQL 模板。DSL 根据已配置的物理映射编译，SQL 通过宿主可信的模板生成参数化查询。两者都沿用共同的主体、维度、类型和空值口径。读取旧协议时，RAW DSL 支持 schema 1—4，DERIVED DSL 支持 schema 4，旧 SQL 可沿用原布局。旧 SQL 缺少原始量声明时，接入方须先补齐口径才能用于累计。[定义格式与兼容边界](../../wind-metrics/src/main/java/com/wind/integration/metrics/spec/MetricDefinitionSpec.java)

### 从定义到一次计数结果

把前面的定义接入业务数据库时，先由应用实现 `MetricJdbcMapping`，提供已核验的表、列及类型。以表 `vcc_transaction` 为例，映射如下。主事实源的 `tableName` 参数为空字符串，关联源才使用定义中的 alias。

| 逻辑字段 | 物理列 | Java 类型 | JDBC 类型 |
| --- | --- | --- | --- |
| `customerId` | `customer_id` | `String` | `VARCHAR` |
| `currency` | `currency` | `String` | `VARCHAR` |
| `authTime` | `auth_time` | `LocalDateTime` | `TIMESTAMP` |

`toJdbcValue` 将归一后的条件值转换为数据库接收的值；本例的字符串和时间类型可原样返回。未登记的事实或字段应拒绝，表列映射由服务端提供。[物理映射契约](../../wind-metrics/src/main/java/com/wind/integration/metrics/jdbc/MetricJdbcMapping.java)

取得定义 `definition`、查询条件 `query` 和映射 `mapping` 后，在查询服务中按以下过程执行。

1. 调用 `new MetricJdbcSqlCompiler(ZoneOffset.UTC).compile(definition, query, mapping)`，取得 `MetricSqlDescriptor`。这里用 UTC 解释时间窗口，业务接入按实际统计时区选择。
2. 从宿主数据源取得连接，用 `descriptor.sql()` 创建 `PreparedStatement`。按 `descriptor.bindings()` 的顺序调用 `setObject(index + 1, binding.value(), binding.jdbcType())`，然后执行查询。
3. 按 `descriptor.projections()` 的“SQL 列别名 → 指标字段名”映射读取结果行，组装 `Map<String, Number> rawMeasures`。本例取 COUNT 原始量，不把 SQL 列别名直接当作业务字段名。
4. 调用 `MetricValueCalculator.calculate` 完成 LONG 类型及空值规则处理。下面的片段接在结果读取之后；该 COUNT 定义不含表达式字段。

```java
import com.wind.integration.metrics.dsl.MetricValueCalculator;

var values = new MetricValueCalculator().calculate(definition, rawMeasures, (field, inputs) -> {
    throw new IllegalStateException("计数定义不包含表达式字段 " + field);
});
Long count = (Long) values.get("value");
```

例如，六条记录中只有两条属于 C-17、USD 且位于九月窗口内，其余四条分别属于其他客户、其他币种、8 月末和 10 月 1 日，最终 `count` 应为 `2L`。SQL 包含主体、维度和含起点不含终点的时间条件，接入方应在自己的表中验证这些边界。仓内的 [JDBC 执行测试](../../tests/src/test/java/com/wind/integration/metrics/jdbc/MetricJdbcSqlCompilerExecutionTests.java#L113)展示了对应的数据准备和参数绑定。

连接、语句和结果集由宿主按事务及资源生命周期管理。这一过程只解决单个已选修订的实时计数，定义发布、版本选择、访问资格和查询路线继续由查询服务负责。

### 查询一个已发布的指标

应用将前面的取数和求值过程接入 `MetricValueQueryService`，使用 Spring 时将实现注册为 Bean。查询服务先固定本次生效的定义修订，检查主体访问资格，再选择实时、快照或分段路线。下面的 `queryService` 指应用已经完成这些装配的实现。

宿主接通上述环节后，业务代码可以查询 9 月的美元授权笔数。9 月 1 日零点计入本次，10 月 1 日零点归入下个窗口。

```java
MetricQuery september = MetricQuery.builder()
        .subjectType("CUSTOMER")
        .subjectId("C-17")
        .dimension("currency", "USD")
        .timeRange(LocalDateTime.of(2026, 9, 1, 0, 0),
                   LocalDateTime.of(2026, 10, 1, 0, 0))
        .build();

MetricResult count = queryService.query("VCC_TOTAL_COUNT", september);
```

查询条件中的 `subjectId`、`subjectType` 标识主体，`startTime`、`endTime` 限定窗口，`dimensionValues`、`parameterValues` 分别承载维度和业务参数。指标身份随查询方法传入。DSL 事实查询要求单个非空白字符串主体，GLOBAL 指标则省略主体 ID。已声明的维度和参数须逐项给全，未声明的容器可以省略或传空映射。上例缺少 currency、多传一个维度，或在 JSON 中拼错顶层字段名，都会被拒绝。应用在入口校验 C-17 的归属和调用资格。[查询条件](../../wind-metrics/src/main/java/com/wind/integration/metrics/query/MetricQuery.java) · [DSL 编译校验](../../wind-metrics/src/main/java/com/wind/integration/metrics/jdbc/MetricJdbcSqlCompiler.java)

### 按用途选择取数入口

日常报表读取生效口径。运营核对已保存的草稿或修订时，可指定修订号做实时试算，所有依赖一并走实时路线。如果要复现某个已发布修订的正式报表，则使用精确引用查询，让该修订沿获准的快照或分段路线取数。派生指标也按精确引用读取依赖，并复用根查询的视图。

批查适用于共同条件下的多项当前指标。默认实现对空输入返回空列表，按输入顺序保留重复编码。任一项失败时整次调用抛错。报表需要跨项一致时，由宿主安排同一读取视图。物化任务单独请求可合并的原始量，以便续算历史状态。

精确引用与原始量查询需要宿主实现，缺少实现时默认抛出 UnsupportedOperationException。依赖修订失效、快照路线找不到唯一已发布计划或覆盖不足时，应向调用方报告失败。[查询服务契约与方法签名](../../wind-metrics/src/main/java/com/wind/integration/metrics/query/MetricValueQueryService.java)

取得计数后，按实际覆盖组合原始量，再生成报表所需的最终值。下文说明历史与实时数据如何合并。

<a id="calculation-results"></a>

## 计算与结果处理

客户 C-17 的 9 月美元授权通过率，需要先取得整个 9 月的批准笔数和总笔数，再计算一次比率。这个顺序决定了快照保存哪些数据、实时查询从哪里接续，以及前端能够展示什么。

### 合并历史与实时数据

假设该客户 USD 维度的两个计数都已连续保存到 9 月 21 日零点，正式读取路线允许其后使用实时事实。查询窗口为 9 月 1 日零点至 10 月 1 日零点，所有区间都含起点、不含终点。

| 实际覆盖 | 来源 | 批准笔数 | 总笔数 |
| --- | --- | ---: | ---: |
| [9 月 1 日，9 月 21 日) | 已提交快照 | 72 | 80 |
| [9 月 21 日，10 月 1 日) | 实时事实 | 12 | 20 |
| [9 月 1 日，10 月 1 日) | 按定义合并 | 84 | 100 |

84 除以 100 的数值结果是 0.84，报表按百分比显示为 84%。如果把两段的 90% 和 60% 直接取平均，会得到 75%，因为两段分母不同。COUNT 和 SUM 跨段相加，MIN 和 MAX 分别取极值。比率和平均值应保留其可合并的组成量，汇总之后再执行表达式、精度、舍入和空值规则。

不同来源可以有不同的实际水位。宿主要按每个 RAW 修订和完整业务键分别核对连续覆盖，再对齐请求范围求派生值。缺片、重叠、覆盖不足或缺少必需字段时应拒绝该次计算。如果走全量快照路线，宿主按完整累计对象可提供的实际范围读取。若报表允许任意选择日期，宿主还需提供能回答该区间的路线和数据。[物化范围及分段规则](../../wind-metrics/src/main/java/com/wind/integration/metrics/dsl/materialization/MetricMaterializationPlanDsl.java)

### 将新增事实并入下一版快照

对于上述两项计数，宿主可以在 schema 4 计划中登记两个精确 RAW 修订，指定客户和币种的业务键来源及保存目标。若采用同一宽表行保存计数，二者要覆盖相同区间并在同一保存组内提交。值表也可作为目标，行到对象的映射和分组事务由仓储实现。

1. **读实际状态。** 按目标、版本、主体和完整维度读已提交快照。设其范围为 `[B,W)`，本例 B 为 9 月 1 日，W 为 9 月 21 日。读取历史时按实际覆盖末端升序核对所有相关记录。增量续算只需取该键覆盖末端最新的完整记录。确无记录时，列表为空、最新记录为空值，读取失败则抛出异常。
2. **取本次增量。** 物化任务固定业务时区和目标末端 E。假设本次 E 为 9 月 23 日，对每个成员调用 `queryMeasures(reference, query)` 读取 `[W,E)` 的精确原始量。声明字段缺失、COUNT 为空或该指标只有不可合并的最终值时应报错。
3. **保存合并结果。** 将旧计数加上增量，生成覆盖 `[B,E)` 的完整状态。保存请求依次携带 `snapshotValue`、`subjectType`、`subjectId`、`dimensionValues`、`coverageStartTime`、`watermarkTime`，本例最后两项分别是 9 月 1 日和 9 月 23 日。仓储按读取侧的规则把原始维度转换成存储键。
4. **确认水位。** 仓储在同一事务中校验并发版本，提交该组的值、覆盖和版本。只有提交成功，E 才是下次读取增量的起点。不同业务键可以独立提交。遇到部分提交、并发冲突或应答不明，先按键回读实际状态，再决定尚需处理的区间。

计划中的刷新粒度决定任务目标。查询只使用实际提交的覆盖。完整快照写入的字段和提交职责可查阅[保存请求](../../wind-metrics/src/main/java/com/wind/integration/metrics/repository/MetricSnapshotSaveRequest.java)和[快照仓储](../../wind-metrics/src/main/java/com/wind/integration/metrics/repository/MetricSnapshotRepository.java)。

### 把结果交给报表

单值通过率从结果的 value 读取，多字段指标通过 fields 读取具名字段。结果还给出实际编码和修订、值形态、主体、执行模式、起止时间和直接组成结果 segmentValues。混合来源的顶层 executionMode 可以为空，报表需要解释来源时可继续查看组成结果。正常空值按定义展示，调用失败和缺字段应保留为错误。[结果字段](../../wind-metrics/src/main/java/com/wind/integration/metrics/query/MetricResult.java)

页面同时需要交易笔数与通过率时，可用主体视图将已选指标映射到 DTO。视图固定主体类型、维度及字段映射。按完整条件组装时需明确主体类型，且恰有一个实现支持目标 DTO。匹配歧义、返回空对象或已选实现取数失败均应报错。使用已有宽表对象时一次读取所需完整记录，保留其版本和覆盖。[主体视图契约](../../wind-metrics/src/main/java/com/wind/integration/metrics/WindMetricsValueResolver.java)

同一请求多处展示通过率，可复用一次求出的结果。确需延迟取值时，把查询绑定为求值回调，在读取字段时调用。回调的每次执行会再次进入其实现，缓存有效期与跨字段一致性由调用方安排。[条件求值契约](../../wind-metrics/src/main/java/com/wind/integration/metrics/WindMetricsValueEvaluator.java)

迁移已有报表时，旧单 ID 和 ID 集合入口仍按首个匹配的视图执行。旧视图收到完整查询条件时默认抛出 UnsupportedOperationException。遇到按币种统计的报表，应让视图直接支持完整条件，保留 currency。若通过旧求值器兼容桥转换条件，独立维度映射必须显式为空映射。[视图分派测试](../../wind-metrics/src/test/java/com/wind/integration/metrics/CompositeMetricsValueResolverTests.java) · [条件转换测试](../../wind-metrics/src/test/java/com/wind/integration/metrics/WindMetricsCriteriaCompatibilityTests.java)
