# 报销助手 Claude 开发指南

开始处理任务时，先读取 [AGENTS.md](AGENTS.md) 和 [code_rule.md](code_rule.md)。两份文件共同规定项目架构、编码要求、验证和交付方式。需求与缺陷分析在 `prompt/`，实施计划与执行状态在 `plan/`，设计和实际验收分别查阅 `design/` 与 `validation/`。

## 从用户操作定位源码

| 操作或问题 | 优先查看 |
| --- | --- |
| 启动、窗口、选择目录和核对控件 | `ExpenseAssistantApp`、`DesktopLauncher`、`ui/Workbench`、`ui/EvidenceEditor` |
| 开单、重扫、任务取消及迟到结果 | `casework/CaseService`、`casework/CaseJobs`、`intake/PathPolicy`、`intake/ScanService` |
| 识别字段、配对和计费 | `recognition/RecognitionService`、`recognition/PageParser`、`matching/ExpenseMatcher`、`matching/ExpenseAmounts` |
| 人工覆盖、草稿版本和数据库升级 | `draft/DraftService`、`draft/DraftStore`、`draft/DraftProjection`、`store/SchemaMigrator` |
| Excel 清单、Word 附件和成对发布 | `output/ExportService`、`output/ExportSnapshot`、`output/ExcelWriter`、`output/WordWriter`、`output/ExportPublisher` |
| WPS 打开、目录和安装包 | `platform/WpsLauncher`、`platform/AppPaths`、`packaging/` |

Java 类均位于 `src/main/java/expenseassistant/`。修改前沿入口核对下游调用和已有测试，优先复用项目现有的用例、数据类型和平台适配层。

## 日常执行

1. 从用户操作复现问题，记录预期行为与实际结果。使用测试目录和样本副本，保持原始凭证及日常使用的草稿库只读。
2. 修改指定方法及完成任务所需的直接调用点。在工作区交付可运行的文件改动，使用 diff 标明位置，并按 `code_rule.md` 处理异常、日志和状态一致性。
3. 用 `mvn -B -ntp test` 或 `mvn -B -ntp verify` 回归。涉及工作台时，在图形会话用 `mvn -B -ntp -Pdesktop-ui verify` 复验。涉及真实 OCR 或 WPS 版式时，同时记录组件、样本和实际验证结果。
4. 交付时列明修改路径、验证命令及结果、仍待验证的条件，并按 `AGENTS.md` 处理开发临时产物和文档任务的清理提醒。
