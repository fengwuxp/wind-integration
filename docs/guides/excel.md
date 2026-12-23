# 读取、导入与导出 Excel

导入客户表时，应用要校验转换后的数据并分批保存。导出报表时，应用先按授权范围取数，再按列定义输出。`wind-office-excel` 提供文件处理和任务执行组件，应用负责数据来源、持久化、事务、权限以及结果发布。

[写出并读回 XLSX](#用同一组列规则写出并读回) · [MVC 导入导出](#在-spring-mvc-中导出和导入) · [动态列与 CSV](#动态列分页导出与-csv) · [多 Sheet](#按行或按列组织多个-sheet) · [任务状态与资源](#任务状态异步执行与资源责任)

本文使用 Wind Integration `4.1.0-SNAPSHOT`、JDK 25，当前 EasyExcel 依赖为 `4.0.3`。先导入 Integration BOM，再添加以下依赖，已有 Spring MVC 应用可沿用原有 Web 配置。[依赖管理](../getting-started/existing-project.md)

```xml
<dependency>
    <groupId>com.wind.integration</groupId>
    <artifactId>wind-office-excel</artifactId>
</dependency>
```

## 文件、业务数据与任务怎样配合

| 处理环节 | 组件负责 | 应用负责 |
| --- | --- | --- |
| 读取文件 | Reader 读取 Sheet 和行，Converter 将单元格转换为对象 | 文件来源、允许的格式与数据量、列约定 |
| 导入业务 | ImportWriter 接收转换后的批次，监听器报告成功及转换失败 | 数据校验、数据库写入、去重和每批事务 |
| 导出数据 | Fetcher 按页取数据，Converter 将对象转成行，Writer 写文件 | 查询条件、稳定排序、访问范围与数据快照 |
| 运行任务 | Task 调用上述组件，TaskInfo 记录进度和状态 | 同步或异步执行、持久任务记录、取消恢复与文件存储 |

`OfficeDocumentTask` 是 Runnable，直接 `run()` 会在当前线程执行；任务类型本身没有后台调度器。对少量数据可直接使用读写工具；需要批量写入、进度与失败行时，再使用导入导出任务。

## 用同一组列规则写出并读回

示例文件有用户名、性别两列。导出时把业务值 Y/N 显示为“男/女”，读回时再转为 Y/N。列描述同时指定标题和对象字段，导出格式化与导入解析分别配置。

将以下三个 Java 文件放在应用的 `src/test/java/com/example/office/` 中运行。MVC 接入时，把需要共用的 DTO 和列定义放到应用主源码目录。导入对象需要可实例化的无参构造及可写字段。

`CustomerRow.java` 定义读写共用的行对象。

```java
package com.example.office;

public class CustomerRow {
    private String name;
    private String gender;

    public CustomerRow() { }
    public CustomerRow(String name, String gender) {
        this.name = name;
        this.gender = gender;
    }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getGender() { return gender; }
    public void setGender(String gender) { this.gender = gender; }
}
```

`CustomerColumns.java` 定义导出和导入规则。非法性别文本会触发转换失败，写入逻辑仍需检查必填项是否为空。

```java
package com.example.office;

import com.wind.office.excel.metadata.ExcelCellDescriptor;
import java.text.ParseException;
import java.util.List;

public class CustomerColumns {
    public static List<ExcelCellDescriptor> forExport() {
        return List.of(
                ExcelCellDescriptor.of("用户名", "name", 24),
                ExcelCellDescriptor.builder("性别", "gender")
                        .printer((String value, java.util.Locale locale) -> switch (value) {
                            case "Y" -> "男";
                            case "N" -> "女";
                            default -> throw new IllegalArgumentException("未知性别代码");
                        }).build());
    }

    public static List<ExcelCellDescriptor> forImport() {
        return List.of(
                ExcelCellDescriptor.of("用户名", "name"),
                ExcelCellDescriptor.builder("性别", "gender")
                        .parser((text, locale) -> switch (text) {
                            case "男" -> "Y";
                            case "女" -> "N";
                            default -> throw new ParseException("性别只接受男或女", 0);
                        }).build());
    }
}
```

运行 `CustomerSheetExample.java` 会生成一个临时 XLSX 文件。写入完成并关闭输出流后，示例重新打开该文件，按导入规则读回两行数据。

```java
package com.example.office;

import com.wind.office.excel.export.DefaultEasyExcelDocumentWriter;
import com.wind.office.excel.utils.WindEasyExcelUtils;
import java.nio.file.Files;
import java.util.List;

public class CustomerSheetExample {
    public static void main(String[] args) throws Exception {
        var file = Files.createTempFile("customers-", ".xlsx");
        try (var output = Files.newOutputStream(file)) {
            var writer = DefaultEasyExcelDocumentWriter.of(output, CustomerColumns.forExport());
            try {
                writer.write(List.of(new CustomerRow("张三", "Y"), new CustomerRow("李四", "N")));
            } finally {
                writer.finish();
            }
        }
        try (var input = Files.newInputStream(file)) {
            var rows = WindEasyExcelUtils.readAsObject(input, CustomerRow.class, CustomerColumns.forImport());
            for (var row : rows) {
                System.out.println(row.getName() + ":" + row.getGender());
            }
        }
        System.out.println(file);
    }
}
```

控制台应依次打印 `张三:Y`、`李四:N` 和文件路径。打开该路径下的文件，确认性别列依次显示“男”“女”。

`readAsObject` 汇总所有 Sheet 的对象到内存，适合数据量可控的读取；默认转换失败通过监听器处理，便利方法没有收集这些失败行，返回列表可能只是成功部分。需要知道哪些行失败时，使用后面的导入任务或提供自己的监听器，不能只比较“方法正常返回”。

### 列是按位置对应，不是按标题匹配

默认 Reader 在每个 Sheet 跳过一行表头、忽略空行，然后按单元格位置和描述符顺序转换。描述符标题不会拿来自动匹配、重排列，也不验证上传的标题是否正确。调用方应控制模板版本、列顺序与必要的表头检查。

导入描述符的 expression 是目标对象的实际字段名，例如 `gender`；它不是导出时可执行的任意 SpEL。默认转换先调用显式 Parser，没有 Parser 时用 Spring ConversionService 转换类型。空白单元格不赋值，缺失必填值仍须由业务校验拒绝。Java record、只有 getter 而没有字段的对象不适合作为这套默认导入目标。

Reader 每 1000 条成功转换的数据调用一次 ImportWriter，每个 Sheet 结束时还会写入剩余批次并触发 `onFinish`。转换失败调用 `onException` 后继续；ImportWriter 抛错会终止本次读取，已经成功写入的前批次不会由 Reader 自动回滚。

批次列表在回调返回后会被清空，不要保留该列表引用交给异步线程；异步持久化需要复制数据并自行处理完成结果。默认 Reader 关闭从 InputStreamSource 取得的输入流。[读取与批次处理](../../office/excel/src/main/java/com/wind/office/excel/read/DefaultEasyExcelDocumentReader.java)

## 在 Spring MVC 中导出和导入

以下两个文件位于应用已扫描的 `src/main/java/com/example/office/`，共用前面的 DTO 和列定义。应用实现 `CustomerSheetService` 并注册为 Bean：`fetch` 执行授权范围内的查询，`importBatch` 完成业务校验和该批次的持久化；模块不替应用创建数据库业务服务。

`CustomerSheetService.java`：

```java
package com.example.office;

import java.util.List;

public interface CustomerSheetService {
    List<CustomerRow> fetch(int page, int size);
    void importBatch(List<CustomerRow> rows);
}
```

`fetch` 从第 1 页开始，接收本批大小，返回非 null 列表；少于 size 时结束，返回整批则继续下一页。应用需要稳定排序并保证分页期间的数据口径，不能每页都返回同一批记录。`ExportExcelDataFetcher.count()` 默认返回 -1，但当前导出任务不会调用它，也不会用它决定结束。

`CustomerSheetController.java` 提供同步下载和 Multipart 上传。下载头在取得、写入响应正文前设置；导入有失败行时返回 XLSX，否则返回成功/失败条数 JSON。

```java
package com.example.office;

import com.wind.office.excel.ExcelDocumentImportWriter;
import com.wind.office.excel.ExportExcelDataFetcher;
import com.wind.office.excel.export.DefaultEasyExcelDocumentWriter;
import com.wind.office.excel.export.ExportExcelTaskInfo;
import com.wind.office.excel.export.SpringExpressionExportExcelTask;
import com.wind.office.excel.read.DefaultEasyExcelDocumentReader;
import com.wind.office.excel.read.DefaultImportExcelTask;
import com.wind.office.excel.read.ImportExcelTaskInfo;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

@RestController
@RequestMapping("/customers")
public class CustomerSheetController {
    private static final MediaType XLSX = MediaType.parseMediaType(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
    private final CustomerSheetService service;

    public CustomerSheetController(CustomerSheetService service) {
        this.service = service;
    }

    @GetMapping("/export")
    public void export(HttpServletResponse response) throws IOException {
        response.setContentType(XLSX.toString());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, attachment("客户.xlsx"));
        var writer = DefaultEasyExcelDocumentWriter.of(response.getOutputStream(), CustomerColumns.forExport());
        try {
            var info = ExportExcelTaskInfo.of("客户导出", writer, 1000);
            ExportExcelDataFetcher<CustomerRow> fetcher = service::fetch;
            new SpringExpressionExportExcelTask(info, fetcher).run();
        } finally {
            writer.finish();
        }
    }

    @PostMapping(value = "/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> importFile(@RequestParam("file") MultipartFile file) throws IOException {
        var columns = CustomerColumns.forImport();
        try (var input = file.getInputStream()) {
            var info = ImportExcelTaskInfo.of("客户导入", columns, input);
            ExcelDocumentImportWriter<CustomerRow> writeBatch = service::importBatch;
            var reader = DefaultEasyExcelDocumentReader.of(CustomerRow.class, columns, writeBatch);
            var task = new DefaultImportExcelTask(info, reader);
            task.run();
            if (info.hasFailedRows()) {
                var output = new ByteArrayOutputStream();
                task.writeFailedRows(output, Locale.CHINESE);
                return ResponseEntity.ok()
                        .contentType(XLSX)
                        .header(HttpHeaders.CONTENT_DISPOSITION, attachment("导入失败行.xlsx"))
                        .body(output.toByteArray());
            }
            return ResponseEntity.ok(Map.of("imported", info.getRowSize(), "failed", info.getFailedRowSize()));
        }
    }

    private static String attachment(String filename) {
        return ContentDisposition.attachment().filename(filename, StandardCharsets.UTF_8).build().toString();
    }
}
```

调用 `GET /customers/export` 可下载文件。上传使用 `POST /customers/import`、Multipart 字段名 `file`，文件列顺序与前面的规则一致。客户端应按响应 Content-Type 区分统计 JSON 和失败行 XLSX；应用采用统一 `ApiResp` 时，可以在自己的成功响应层包装相同统计信息。可读取但没有数据行的表可能得到 `imported=0, failed=0`，这不代表至少导入了一行；是否接受空表由应用判断。损坏或零字节文件的读取异常不能作为空表成功处理。

失败行文件在原始单元格后增加失败原因，方便修正后重新提交。本例显式使用 `Locale.CHINESE` 得到“失败原因”列；当前实现只对这个 Locale 值使用中文，其余使用 `Failure Reason`。失败行数量可能较多，当前任务会把失败行保存在内存，本例又把失败文件缓冲为 byte[]；同步接口应限制规模，较大的结果采用临时文件或异步结果发布。

这里成功行可以已经写入。失败行下载不是整个导入事务已回滚的证明，也不是 ImportWriter 执行失败后的完整错误报告。`importBatch` 若涉及多个写操作，应明确批内原子性；同一文件重传时的业务唯一性和重复处理由应用保证。

导出中正常完成会调用 `writer.finish()`；本例 finally 也确保异常路径尝试结束 Writer。当前 EasyExcel 的 finish 可重复调用，外部输出流没有被这个 Writer 关闭。若导出中途失败，客户端可能已经收到部分文件，不能再把同一次响应切换为成功 JSON。需要先完成后发布的结果应输出到临时文件，确认成功后再提供下载。

## 动态列、分页导出与 CSV

`ExcelCellDescriptor` 的 title 表达列标题，expression 表达取值，width、Printer、Parser 分别控制宽度、输出文本和输入解析。导出表达式以当前行对象为根，例如对象字段 `name`、Map 字段 `['name']`；空 expression 把整行交给 Printer。表达式来源应是应用认可的列定义，不直接执行用户提供的任意脚本。

`ExcelCellQuickBuilder.with(CustomerRow.class)` 可按应用选择的字段构造列，例如下面片段放在已有装配方法中，导入 `ExcelCellQuickBuilder` 后使用：

```java
var columns = ExcelCellQuickBuilder.with(CustomerRow.class)
        .column("用户名", "name")
        .column("性别代码", "gender", cell -> cell.width(12))
        .build();
```

它既可从成员字段，也可从 getter 构造导出列；`forClass(type, orderedFields)` 可指定顺序。未显式给标题时默认尝试 Swagger `@Schema` 的 description/name，再回退字段名；采用该能力时确保应用运行类路径有对应注解依赖。内置格式化包括布尔“是/否”、描述性枚举、日期时间及集合等；业务格式以明确的 Printer 为准，不要假定显示文本都能由默认导入反向转换。

`SpringExpressionExportExcelTask` 默认每次取 5000 条，本例显式改为 1000。每批转换后写入 Writer，返回短批后结束；任务不根据 count 预取全部数据。Writer 在新增批次会使当前 Sheet 达到或超过 1,048,575 条时切到下一 Sheet，Sheet 从 `Sheet1` 命名。它不是把任意大批次自动拆开的算法，单批数据仍需控制在合理大小。

没有多 Sheet 或样式需求的表格可使用 `DefaultCsvDocumentWriter/Reader`，它们同样位于 `wind-office-excel`。CSV Reader 用 UTF-8、跳过首行，按相同列规则批量转换；CSV Writer 的 `finish()` 会关闭底层输出，和上述 XLSX Writer 的流责任不同。向表格软件导出不可信文本时，可选择 `ofEscapingFormulas(...)` 中和公式型单元格文本；这不会增加持久化、并发或内存保证。[CSV 实现](../../office/excel/src/main/java/com/wind/document/csv/)

## 按行或按列组织多个 Sheet

`ExcelTemplateRender` 用构建器生成新工作簿的布局，不读取现有 XLSX 文件中的占位模板。先选 Sheet，再用 `rows()` 追加行块，或用 `cells()` 提供列块；同一个 Sheet 只能采用其中一种模式。

下面完整主类复用前面的 DTO 和导出列，生成明细与统计两个 Sheet：

```java
package com.example.office;

import com.wind.office.excel.template.ExcelTemplateRender;
import java.util.List;

public class CustomerLayoutExample {
    public static void main(String[] args) {
        var render = ExcelTemplateRender.withTemp("customer-layout")
                .sheets(0, "客户明细")
                .rows().titles(CustomerColumns.forExport())
                .data(List.of(new CustomerRow("张三", "Y"), new CustomerRow("李四", "N")))
                .rows().single(List.of("总数", 2))
                .sheets(1, "统计")
                .cells().single(List.of("项目", "数量"))
                .cells().single(List.of("客户", 2))
                .build();
        render.render();
        System.out.println(render.filepath());
    }
}
```

第一个 Sheet 是两列明细，末尾追加总数行；第二个 Sheet 的两个列块转置后为 `项目/客户`、`数量/2` 两行。`titles(...)` 用于标题及字段表达式，`expressions(...)` 只定义表达式；`style(columnWidth, rowHeight)` 调整样式，默认列宽 18、行高 25。

`data(List)` 接受已有数据，`data(fetcher)` 接受按页读取，默认 fetchSize 为 500，需保持正数。尽管 Fetcher 按页调用，当前实现仍先把一个 Sheet 的所有结果汇总到内存，再写 Sheet；`cells()` 还进行转置，不适合据此承诺大表流式输出。同一行/列块新增 Fetcher 会替换该块之前的动态 Fetcher；需要多个独立数据段时明确新增 rows/cells 块。

`withTemp` 分配新的临时路径；`withPath/withFile` 在 render 时会删除并重建同名目标，父目录需预先存在。调用方应选择可覆盖的输出位置并管理下载后清理；不要把原始上传文件作为输出路径。[布局渲染](../../office/excel/src/main/java/com/wind/office/excel/template/ExcelTemplateRender.java)

## 任务状态、异步执行与资源责任

TaskInfo 保存任务 ID、名称、开始/结束时间、状态及成功/失败行数。工厂创建时为 WAIT，默认 ID 是 32 位随机字母数字；`run()` 更新执行状态，时间使用系统默认时区的 LocalDateTime。这些信息在当前对象内，不自动持久化，也不提供独立总行数字段；`isEnd()` 只检查结束时间是否已设置。

当前任务状态存在具体限制：基类在 `doTask()` 正常返回后统一设置 COMPLETED。导入有转换失败行时可能仍以 COMPLETED 结束；取消或中断状态也可能被这个更新覆盖。导入的状态同步回调不负责停止 Reader；导出在检查终止状态前仍可能抓取并写入一批。不要只依赖状态枚举判断全部成功或取消已经停止，须结合抛出的异常、失败行数和实际业务写入结果。

导出抓取/写入抛错时会标记 FAILED，但不会自动完成 Writer 收尾；自定义运行入口要像同步例一样安排 finish 和流释放，并避免把不完整文件发布成成功结果。`stateSyncer` 是读取应用任务状态的扩展点，不是任务队列或事务恢复器。[任务执行](../../office/core/src/main/java/com/wind/office/core/AbstractDelegateDocumentTask.java) · [导入任务](../../office/excel/src/main/java/com/wind/office/excel/read/DefaultImportExcelTask.java) · [导出任务](../../office/excel/src/main/java/com/wind/office/excel/export/SpringExpressionExportExcelTask.java)

异步导出由应用组合：保存查询条件与任务记录 → 调度执行 → 写临时文件 → 检查结果 → 上传对象存储 → 保存可访问的结果位置。文件链接的权限、有效期、重试与清理由应用实现；OSS 用法见[对象存储接口](common-apis.md)。提交到线程池不等于文件已可下载。

接入时，先核对示例文件与读回结果，再用 MVC 接口下载并回传文件。把一行性别改成非法文本，检查失败行文件和成功行的实际写入结果。数据库事务、文件大小限制、内存负载、对象存储上传、后台任务恢复和取消机制需在应用中分别验证。

[返回 Wiki](../README.md)
