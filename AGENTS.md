# 报销助手项目约束

## 项目与交付目标

报销助手是面向 macOS 和 Windows 的本地桌面应用。用户导入报销目录，核对识别结果、费用和附件，从同一草稿版本生成 Excel 报销清单与 Word 打印附件，再用 WPS Office 预览和打印。扫描、识别、配对、草稿和导出均在本机处理。

- 在仓库中交付完整、可构建的修改。优先采用小范围 diff，交付时列明文件路径、关键修改位置和验证结果。
- 从任务相关需求、设计和入口开始，按调用链阅读必要代码。保留已有工作区修改。编码细则见 [code_rule.md](code_rule.md)。
- 需求、缺陷描述和分析写入 `prompt/`。实施步骤、执行状态、验收安排和回退方案写入 `plan/`。设计基线放在 `design/`，实际验收证据放在 `validation/`。
- 业务口径、数据兼容、模板映射或交付范围存在足以改变实现的歧义时，先核对需求、现有实现和已确认的样本。仍无法确定时再向用户确认。

## 技术栈与目录

| 层级 | 技术与配置来源 |
| --- | --- |
| 运行与界面 | JDK 21、JavaFX、Maven，构建与依赖以 `pom.xml` 为准 |
| 存储 | SQLite 与 sqlite-jdbc，迁移资源位于 `src/main/resources/db/` |
| 凭证识别 | PDFBox 读取文本和渲染，本机 Tesseract OCR 补识别，随包组件以 `packaging/components.json` 为准 |
| 文档 | Apache POI 生成 XLSX、DOCX，WPS Office 负责办公预览、转换和打印 |
| 验证与打包 | JUnit 5、Maven Surefire / Failsafe、目标平台 JDK 21 的 `jpackage` |

| 路径 | 职责 |
| --- | --- |
| `src/main/java/expenseassistant/` | `ExpenseAssistantApp` 为 JavaFX 应用入口，`DesktopLauncher` 为安装包入口 |
| `ui/`、`casework/` | 工作台、核对编辑、用例编排与后台任务 |
| `intake/`、`recognition/`、`matching/` | 导入与路径校验、逐页识别、凭证配对与金额口径 |
| `draft/`、`store/` | 草稿、人工覆盖、版本投影、事务、迁移与实例锁 |
| `output/`、`platform/` | 模板归档、文档生成和发布，以及应用路径与 WPS 适配 |
| `src/main/resources/`、`src/test/` | SQL、样式、版式参数，以及单元测试、集成测试和样本清册 |
| `packaging/`、`release/`、`target/` | 打包脚本与组件锁定清单、发布产物、Maven 中间产物 |
| `data/` | 公司模板、报销规定和本地凭证资料，按原始资料管理 |

表中 Java 包目录均相对于 `src/main/java/expenseassistant/`。

## 启动与验证

从仓库根目录使用 JDK 21 执行。

```sh
mvn -B -ntp javafx:run
mvn -B -ntp test
mvn -B -ntp verify
mvn -B -ntp -Pdesktop-ui verify
```

- macOS 可双击或执行 `./启动报销助手.command`。脚本按离线模式启动，要求本机已有 JDK 21、Maven 和所需依赖缓存。真实 OCR 测试通过 `-Dexpenseassistant.ocrRoot` 指定已验证组件目录。
- `verify` 包含常规集成测试。`desktop-ui` 配置启用 JavaFX 工作台集成测试，需要可用的图形会话。按改动范围运行已有测试，并据实记录跳过和环境受阻项。
- 手工启动或故障注入使用独立的测试应用数据、缓存和输出目录。可通过 `expenseassistant.dataDirectory`、`expenseassistant.cacheDirectory` 和 `expenseassistant.defaultOutputRoot` 覆盖默认值。需改动样本时使用副本。测试结束后退出本次启动的应用及其测试子进程。
- 涉及 XLSX、DOCX 版式时，用 WPS 核对打印范围、分页、中文字体、合计及附件说明。需验收实体打印时，以实际打印结果为准。

## 本地发布与清理

- 功能和缺陷修复应从用户日常使用的桌面入口复验。实施及 macOS 本机验收通过后，本轮交付须完成 macOS 正式本地发布。将验证通过的版本化 DMG 归档到 `release/macos-arm64/`，记录正式版本、包路径、SHA-256 和验证结果。Windows x64 构建与实机验收单独推进，待验项如实登记。macOS 按本平台的验收结果发布。
- 用 `packaging/macos/package.sh` 或 `packaging/windows/package.ps1` 在对应的 macOS arm64、Windows x64 环境构建。每次正式发布核对 `pom.xml`、发布版本台账和组件清单中的版本、平台及摘要。
- 使用隔离数据验证候选包。涉及数据库或模板升级时，先核对备份和恢复路径，再实测升级。发布、安装、干净机离线运行、WPS 预览和实体打印按实际完成情况记录。
- 阶段完成、新版本验证通过及任务结束前，检查并清理归属明确且已无用途的开发临时脚本、缓存、重复发布包、被替代的构建版本和中间文件。保留当前有效发布版本、必要回滚备份、验收证据、源码、配置、原始资料和最终成果。用途不明的文件先确认。
- 单独交付 Word、Excel、PPT 或 PDF 等文档时，在最终交付中列出可清理的临时脚本、预览图、中间文件或校验报告及其所在目录，待用户明确要求后再删除。

## 用户环境约定

- 需要办公软件进行文档创建、编辑、预览、转换或打印时，统一使用 WPS Office。禁止使用或安装 LibreOffice，也禁止调用 `soffice` 做后台转换。
- 新建办公文档默认用宋体。用户指定字体或业务模板已有字体时，按任务要求及模板处理。
- 在本机安装大模型或为安装、运行而下载模型权重，需要用户明确授权。
- 技能的说明、脚本、参考资料或模板发生实际改动时，同步递增版本号并追加带日期的修订记录。无既有版本约定时从 `1.0.0` 开始，在 `SKILL.md` 的 YAML `metadata.version` 记录版本，并设置「版本与修订记录」章节。

## 参考资料

- [总体设计方案](design/总体设计方案.md)、[详细设计方案](design/详细设计方案.md)、[交互原型](design/原型设计.html)
- [开发计划](plan/plan-20261119-报销助手开发.md)、[开发执行记录](plan/plan-20261119-报销助手开发执行记录.md)
- [macOS 候选版验证](validation/1.0.0/macos-arm64/候选版验证记录.md)、[Windows 待验记录](validation/1.0.0/windows-x64/待验记录.md)
