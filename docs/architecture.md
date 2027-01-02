# 架构与机制

本文档说明 novel-factory 的模块划分、生成管线、存储契约，以及每一项机制的**出处与实现要点**。
所有条目都对应真实代码，标注了文件与类名，便于按图索骥。

- [1. 模块划分](#1-模块划分)
- [2. 生成管线](#2-生成管线)
- [3. 存储契约](#3-存储契约)
- [4. 机制清单](#4-机制清单)
- [5. 跨切面设计原则](#5-跨切面设计原则)

---

## 1. 模块划分

六个 Maven 模块，依赖单向，`domain` 是唯一承载业务机制的地方：

| 模块 | 职责 | 内部依赖 |
|---|---|---|
| `novel_factory-types` | 枚举、值对象 | 无 |
| `novel_factory-api` | 请求/响应 DTO | 无 |
| `novel_factory-domain` | **全部机制**：管线节点、质量策略、记忆层、提示词装配、作业调度 | types, api |
| `novel_factory-infrastructure` | 文件仓库、Qdrant 向量库、LLM / Embedding 网关 | domain |
| `novel_factory-trigger` | HTTP 端点 + 请求装配 + Web 守卫 + 异常出口 | domain, api, types |
| `novel_factory-app` | 装配、配置、启动 | trigger, infrastructure |

domain 通过端口接口对外，infrastructure 提供实现：

| 端口（domain） | 实现（infrastructure） |
|---|---|
| `adapter/llm/LlmGateway` | `SpringAiLlmGateway` |
| `adapter/llm/EmbeddingGateway` | `SpringAiEmbeddingGateway` |
| `adapter/repository/IStoryRepository` | `StoryRepository`（文件仓库） |
| `adapter/repository/VectorStore` | `QdrantVectorStore` |

技术栈：Java 17、Spring Boot 3.4.3、Spring AI 1.0（OpenAI Chat Completions / Anthropic Messages / OpenAI Responses 三协议，网关按 ai-api.protocol 分派）、Qdrant java client 1.14.1（gRPC）。

trigger 内部按角色分包，控制器只做「解析 → 调用 → 返回」：

| 包 | 职责 |
|---|---|
| `trigger.http` | `@RestController`：解析请求、调用领域服务、返回 DTO，不含业务规则；业务异常码（`AppException`）→ HTTP 状态在端点内集中映射 |
| `trigger.web` | 与具体端点无关的 Servlet 层组件（跨站写请求守卫） |
| `trigger.advice` | 统一异常出口：入参类错误码（0002/0003/0004）→ 400，其余 → 500；409/502/503 等端点特有意状态码仍由端点自己抛 |

**trigger 只认 api DTO**：不得 import `domain.novel.model.*` 下的实体/值对象/聚合根，
也不持有 `domain.novel.config.*` 的配置 bean。领域对象的读写、DTO 双向转换、命令装配（`StoryCommandAssembler`）
全部归 domain 服务（如 `service/manage/StoryManageService`、`StoryJobService` 的 DTO 门面、`LlmRuntimeConfig.viewFull`）。
该边界由 `novel_factory-trigger` 的 `ArchBoundaryTest` 三条 ArchUnit 规则强制守护，破坏即构建失败。

domain 的 `model` 包是纯数据层：无 Spring 注解、无文件 IO，且不得反向依赖 `service`/`adapter`/`config`
（规则 B 守护）。`service` 下的行为类（静态工具、策略、`@Component` 配置服务）不属于 `model`。
`model` 包带 `package-info.java` 写明上述纪律；其余 domain 子包按需补充包注释。
读陌生代码时先看包注释，通常能省掉一次从 controller 往下追的搜索。

## 2. 生成管线

### 2.1 批级节点链

`StoryGenerateService` 驱动一条显式的节点链（`domain/.../service/armory/node/`，共 11 个节点）：

```
RootNode
 └─ ValidateUserInputNode
     └─ BuildStoryContextNode          # 故事设定 + 章节带目标窗口化
         └─ BuildVolumeBlueprintNode    # 卷蓝图
             └─ BuildStageBlueprintNode # 阶段（弧）蓝图，含时间跳接判定
                 └─ BuildChapterPlanPromptNode
                     └─ CallChapterPlanLlmNode
                         └─ ParseChapterPlanNode
                             └─ ValidateChapterPlanNode
                                 └─ GenerateChapterContentNode
                                     └─ PersistChapterPlanNode
```

两个非显然点：

- **正式生成不设人工裁决点。** 计划通过结构校验后直接进入正文生成，异常一律以明确失败终止，不挂起等待人工放行。
- **跨阶段批次的计划是惰性分段生成的**：只装配首段，后续段在正文推进到段边界时用最新记忆即时规划，避免整批计划基于陈旧大纲。

### 2.2 逐章循环（ChapterWorker）

`domain/.../service/armory/worker/ChapterWorker` 是每章的实际执行体，顺序大致为：

1. 惰性分段规划（跨阶段批次按段规划，避免用陈旧大纲）
2. 取消 / 预算检查（命中预算熔断则**当前章写完即停**，此前章节均已落盘）
3. **分层记忆前缀装配**：末态红线 → 记忆块 → 风格警示 → 疲劳词红线 → 一致性索引 → 禁泄清单 → 指纹 → 情节黑名单 → 审校反馈回灌 → `PromptBudgetGuard` 统一裁剪装配
4. 章节契约判定与写作模式选择（FREE / RECOVERY）
5. 写作材料装配（`ChapterWorker.prepareWritingPlan` 调用 `WriterContextAssembler` 确定性装配 `ChapterWritingPlan`，不另调模型）
6. 正文生成（2 次尝试 + JSON 修复 + 正文主体抢救）
7. 主编轻精修（`ProseScalpelService`，信号门控刮油刀，仅命中机械文风信号时单次触发）
8. 审校 → 修订 → 复审闭环
9. 候选选优（低置信章触发）
10. 质量债结算、逐章摘要、检查点落盘

### 2.3 小幕整幕连写模式（MINI_ARC，已落地）

新书默认采用 `MINI_ARC`。生成前检查点将模式和章数上限写入 `story-meta.json`，0 表示未设上限。续写遵循已保存的模式。旧书缺少模式时，只有摘要中已有合法幕起点的记录才恢复为 `MINI_ARC`，其余走 `LEGACY`。

构想与正文共用已公开的人物约束。筛选缓存同时绑定底稿、当前大纲段原文和规则版本。明确的行为禁令触发语义核验，冲突必须给出能逐字定位的规则和原句。显式启用交付核验时，`ArcDeliveryContract` 在写前冻结本幕作者要求，按整幕最终正文与章界核验。审校不可用时不核销旧债。正文版本改变会阻止旧依据的生成稿或终审结论提交。

达到上限且启用终审时，末幕提交同时记录 `PENDING_FINALE_AUDIT`。工作台通过 `POST /api/stories/{storyDirName}/finale/retry` 补审，串行检查末幕章号、正文版本与待处理编辑，更新结论和检查点，不追加章节。

- **路由**：`BuildStoryContextNode` 与 `EnsureCharacterDecisionProfilesNode`（作者显式开启的人物能力）之后，`MINI_ARC` 由节点 `get` 直达 `GenerateMiniArcNode` → `PersistChapterPlanNode`，不再进入卷蓝图、阶段蓝图、`BuildChapterPlanPromptNode`、`CallChapterPlanLlmNode` 或 `ChapterWorker.generateAll`。`LEGACY` 路由与逐章循环保持原样。
- **一幕循环**（`GenerateMiniArcNode` 负责批内逐幕循环）：
  1. 底稿准备：`MiniArcPlannerService.prepareAuthorBible` 复用作者生效设定、`StoryCommandAssembler.splitProtagonistAndCharacters` 与 `StoryBibleParser`，按完整句/人物条目编号。开书、作者修改底稿或推进至新大纲阶段（复合指纹含当前大纲段区间）时让模型只返回当前可见片段编号（`CHAPTER_PLAN` 路由，`mini-arc-bible-filter` 标签，附当前大纲段原文；仅按章号选段时标为作者大纲参考段），程序按作者原文顺序回取；编号与复合指纹缓存在幕末 `arcReview` 上，不改写世界观落盘。排戏可见完整作者方向，写手只见筛后原文且角色条目按当前构想相关度再筛。
  2. 排戏：`planArc` 输出 `when`（大致时间意图）与一段 `conception`（构想）以及可选 `queries`；输入包含作者生效要求、大纲原文窗口（`OutlineSegmentParser` / `StoryPacing.align` / `ChapterGoalWindowPolicy`，章号仅作参照）、世界与主角原文、按章追加的近期时间线、稀疏实写进展投影（只列来源章与实际结果，大纲关联仅用于检索排序）、与写手一致的本幕参考篇幅（单幕自然上限 3 章，约 4000–6000 字且受正文 `maxTokens` 约束）、近期各幕篇幅与章名、紧邻上幕的实际 `result`（缺失时退回该幕 progress/brief/末章摘要，空字符串不回填）和相关人物档案。上幕起止章只取已提交幕末记录与合法范围，不因交接 `result` 为空而丢失，用于场景时钟取同幕最后节点；上幕正文节选、旧约补充与排戏前远处检索仍各自保留非空结果条件。大纲窗口与阶段核对区分依据：仅按章号选段时称作者大纲参考段，取消要求直接推进到下一阶段起点的断言；有年份锚、学籍或落后依据时保留当前段/后续段窗口与出处。阶段目标只按强分隔和逗号拆分，顿号并列的人名或学科保留在同一目标内；回放按同阶段键与目标原文匹配，旧残句完成不关闭新版整句目标。排戏不再注入上幕尾文、逐幕详细回顾、动态事项清单、已结清提醒或进展引文；整书故事概述只在缺少有效大纲时作为方向来源。
     排戏展示时将时间与篇幅、已准入的全书篇幅安排、相关大纲和风格设定合为连续的方向区。保留原窗口内所有阶段原文，避免把同一行的跨段约束或阶段名随下段事件删掉。排戏核对旧约和成长出处时，只用已入选且完整保留的实写材料去重，章名和作者计划均不能代替实写。仅合并完全相同的格调和语气，保留视角、世界与主角的可见原文。检索、选材、收官判断与预算准入仍用原材料，方向区不设硬字数上限。
     续幕排戏对照大纲、前几幕的篇幅与人物处境变化，判断哪些事值得展开、哪些可以略写。篇幅与章名只展示最近至多三幕，按时间顺序列出，每幕合计 `validChars`。新式记录以幕末回顾划分，旧稿依幕首标记分段，无标记时沿用每四章一组的回退。其他材料沿用精简前的篇幅成本确定准入（纯旧稿从最早幕首计一组，混合稿中旧段按四章计）。待其余材料和出处预算确定后，按真实幕界从近到远放入整幕，最多使用原占用和仍未分配的余量。节省的空间不补选其他材料。旧档缺有效字数时，若整幕都有 `contentLength`，则单独标为正文字符数。两种口径都不完整时显示篇幅未知。输入空间不足时优先保留最近一幕的完整记录，仍放不下就去掉篇幅提问，保留处境与取舍判断。阶段目标的 `IN_PROGRESS` 只表示曾有该标注，保留出处章号，完成情况仍待核实。排戏不按字数自动切换剧情。
  3. 按需取证与选材：上幕交接与排戏共用 `previousArcResult`，不再另附整篇回顾。`HistoryManuscriptLookupService` 按批一次读取原稿、新提交章节增量追加（`appendCommitted`），从紧邻已提交上幕的 `nearSources` 近期位置、排戏显式 `queries` 保底检索（`QUERY_HIT`，每条 query 按自身分录取不同章 Top-2）、进展/事实出处直取、历史 `factChanges`（活动事项当前 B 值已说明现状时不再重复生成 FACT_HISTORY 文字；已结束事项保留最新结果与终止依据）和构想子句窗口收集候选，按 `NEAR > QUERY_HIT > 其余` 分层优先进入选材。编号和预算分配前，去掉上章尾文已整段覆盖的原文候选；与尾文重叠超过 200 字的大段候选在选材展示侧折叠重合后缀以节省预算，短问答保留完整。其他窗口按章段去重，合并上限为 900 字符。选材输入预算与写手前缀对齐（`max(planPrefixChars, totalPrefixChars)`），不被排戏 8000 字上限卡死。有候选或相关现状时调用一次选材（`CHAPTER_PLAN` 路由，`mini-arc-select` 标签），只用 `ids` 数组返回选中的编号，程序按编号从已准入的原文和事实中分别取回材料，**不能改写构想或时间**；同类材料按相关性排序，B 与 C 共享扣除前缀后的预算，交替取完整条目，一侧用尽后另一侧继续。原始构想与时间意图只读直达写手；没有 B 和 C 可选时直接空返回，只有 B 时仍按相关性筛选而不全量透传；合法空选不补满；技术失败与无模型回退只从相同预算内已准入、已去重的材料中取，不绕过未公开作者资料边界；故事记忆检索关闭时不读原稿。
  4. 整幕连写：`ChapterWorker.writeArcProse`（`CHAPTER_CONTENT` 路由，纯文本输出，标签 `mini-arc-write-第N章`）一次写完整幕；单章作者参考字数结合剩余可交付章数与正文 `maxTokens` 给出软篇幅参考，不写逐章场景或强制收笔。选材与写作拿到同一段已确定会展示的尾文（启动续写与批内续写统一取末 800 字，上游更短时原样使用不补齐）；写手按叙述与设定（作者要求、视角和可见底稿）→ 相关人物（已公开的“姓名：主角的称谓”可按称谓匹配）→ 原始构想及大致时间 → 入选原文 → 实际时间和尾文 → 相关既有事实与约定 → 人物现状与底色 → 写作任务装配。先按原块和优先级确定准入、纠偏证据与可补出处，再合并展示。格调与语气去除首尾空白后相同才合写。现状和底色独立入选，两者都有时先列现状，再列设计卡并注明旧卡的建档时间。仅有底色时仍放在构想之前。首条实际入选的事实附带来源说明，提醒写手相对期限从约定时算起，后续原文明确有变时以较新的实际结果为准。预算紧张时事实优先于可选原文，同一段原文或与已保留窗口重叠的候选只提供一次，尾文已完全覆盖的段落不再重复提供。
  5. 幕末整理与分章：`MiniArcSummaryService.summarizeArc`（`CHAPTER_SUMMARY` 路由，标签 `mini-arc-summary-第N章`）读编号后的完整定稿，一次返回 `chapters[{end,title,summary,timePoint?,timeParagraph?}]`、整幕 `result`（点明当事人和重要处境变化，无实质变化可为空字符串）、`nearSources`（若干需要紧接的原文段落位置，仅存位置不存转述）、`factUpdates`、可空 `progress`。`brief` 由最终分章的章号和各章概述拼接，生成与编辑回流共用，不再由模型另写。整理时旧事实以本幕定稿为主要匹配依据，新增 `SET` 的 `ref` 填 JSON 空值，兼容字符串 `"null"`。整理提示要求只维护持续有效的客观约束和未了约定，核对首次确定和实际改变的身份、关系、归属、定价等，数额和单位照录原文，保留成立条件。按“主体＋具体事项”分条，只提交幕末最终有效值，变化须有原文直接支持。当前年龄、临时状态、日常物件、一次性收支和已了结的经历不新增，临时待办只标原文位置，相对期限保留约定时点。已完成的事只留持续有效的结果。提示要求先查旧项，省略重复确认和换说法。程序只去掉同名同值且出处相同的重复提交，不自动合并不同来源。事实以章段位置为依据，只有模型提供且在所标范围内逐字匹配的短引文才存入 `evidence`，沿用状态引文长度上限，缺失或过长时不复制正文。每次写入旧项（同幕或跨幕）都要同时命中有效编号与原事项名，缺名、错名或未知编号跳过，不转新增。`SET` 沿用原身份、名称和类别，只在现值变化时更新值和来源。`END` 用于明确兑现、结清或失效的事项。此规则只在整理时执行，不改变已有记录的重放。每章可选 `timeParagraph` 指向时间原话所在的整幕段号，排戏预期时间不再展示给整理。解析严格完整（`JsonParseFallback.parseComplete`），章界或概述不完整、整幕结果或变更错放进单章时，在同一草稿上重试一次。`MiniArcSplitter` 按非空自然段编号、按原串偏移切割，去重升序、末切点覆盖全文、超出本批可交付上限时逐轮合并总长度最短的一对相邻片段；自由分章时按单章目标字数的 55%（默认 1100 字）作短章下限，将过短碎章定向并入左右较短一侧相邻章，并通过无损拼回校验（含空行与原串偏移）。
  6. 原子提交：每章仍写 `chapters/chapter-XXXX.txt` 与同章号 `ChapterSummaryEntity` 和 `committed-plan-N.json` 兼容归档；`arcReview`（含 `result`、`nearSources`）、`factChanges` 只落在本幕最后一章摘要上，时间节点按最终章界写入对应章。`ConsistencyIndexService` 同步将小幕动态事实与逐章时间投影入 `consistency-index.json`；小幕依赖内存原稿检索，不再逐章写旧向量集合。`arcOutcome`、`arcStart`、`estimatedSpan`、结束信号在新记录中不再写入。正常生成、显式审校换稿、编辑回流共用同一 `ArcReview` 组装方法；旧书缺 `result`/`nearSources` 时按原路径续写，不补跑模型、不改原稿。批末体检落盘至 `generation-records/run-XXXX/health-report.json` 与 `health-report.txt`。
- **模型与规则隔离**：排戏/选材/正文使用短提示和原网关路由；`miniArcMode` 下 `HardConstraintStrategy` 与 `GenreMaterialStrategy` 不再注入旧 `plan-targets` 或题材模板，`LlmInvokeService` 的复盘键按职责标签加前缀，同路由的排戏、选材与正文记录不互相覆盖。运行记录按幕首章号和职责区分；`mini-arc-<start>-record.json` 另附可选 `factProposalReview`，按原顺序记录每条 `factUpdates` 的处理结果（新增、更新、结束、待核、同值或重复跳过、拒收及原因、原值与拟写值短摘、旧来源章、本幕段号与核实后的章内位置，END 不记新值），无提案记 `total=0`，全部拒收仍逐条可见；该复盘不进入 `ArcReview`、动态事实、检索索引或提示词，写入失败不影响已提交事务。

### 2.4 动态事实、时钟与编辑回流（新式小幕）

- **动态事实重放**：`DynamicBible.replayFactMap/currentFacts` 从已提交 `factChanges` 按顺序重放。没有新式 `arcReview` 的存量小幕书以最后一个旧视图作内存起点；新旧混合时以首个新幕之前的旧视图初始化、之后只重放新变更，再叠加重启可重建与 `withAuthoring` 作者纠错。未提及、未入选、不相关都不触发 `END`。`BibleFact.factId` 由程序按「首次来源章-该章序号」分配（如 `3-1`），不同约定即使同名也按 `factId` 共存或定点 `END`；旧数据无 `factId` 时按原键兼容重放，短编号 `B1…` 只在本轮提示内有效，引用不存在的编号不执行破坏性 `END`。
- **来源与证据**：`factUpdates` 和 `progress` 以本幕正文段号区间定位，程序取定稿逐字原文并在映射到最终分章后换算成「实际来源章号 + 该章本章内段号」（`chapterNo`、`endChapterNo`、`paragraphStart`、`paragraphEnd`），无法定位到定稿的条目直接丢弃。约定保留原话与条件，不自动求和或改写义务。每条事实提案的处理结果只写入运行复盘，不改变写入权限、主体校验、重放或有效/待核账本行为。
- **[小幕时间线](mini-arc-memory-hardening-plan.md)**：按章号从已提交摘要读取时间节点。整理时每章最多标一处主线时间，程序核对原句、换算章内段号并拒绝明确倒退的日期。排戏、选材、写作及下次整理读取最近六个节点。缺少当前年份时不回捞旧年份锁定大纲。兼容原有幕末格式。
- **章数边界**：每幕最多可交付章数取「本批剩余、全书 `maxChapterCount` 剩余、下一个作者条目生效章之前的章数（仅在边界大于本章起始章时）」的最小值。章数是交付边界，不倒推剧情日期；达到本批数量不自动宣告全书完结。只有到达全书上限且显式开启审校（`story.audit.enabled=true`）时才执行末幕终审（`ChapterWorker.reviewMiniArcFinale`）。
- **小幕收官**。全书余量为生效上限减已交付章数。只剩一章时排戏和写手都明确收笔。余量在本幕交付范围内，且不超过本幕参考字数除以短章合并下限向上取整的估计章数时，两处都提示可能收官，依据关键后果是否落定决定如何收笔。估计值不限制实际分章。离上限仅两三章但本幕预计无法触及时，排戏仍提示集中收束。原始章段从第一章连续覆盖、末段有明确全书收尾标记时，按作者终点与有效上限中较早者等比换算累计边界。标记后直接说明结局待定时不据此倒排。长纲在倒数第三段开始对照末两段原文，按输入预算整块加入排戏，保留既有实写定位，不据此变更年龄、目标状态或自动停书。缺段、重叠或压缩后有段不足一章时不按段分配。
- **小幕终审取证**。首审与手动补审共用末幕全文和早幕正文。最多取四个有版本的早章，每章最多 1200 字符连续原文。先按作者事项分散取证，有余位再补同一大纲原段的不同后果。通过项的引文须在展示的对应章节中连续出现，最多 80 字，省略号须原样出现。超长、拼接或来源版本不符时保留待核。引用通过只能说明原句存在。终审开关、触发时机和提交时的全书版本检查不变。
- **人工编辑回流**：`ChapterEditService` 对 `MINI_ARC` 书按组回流——新幕中某章被改时从该幕幕首 `startChapter` 开始，把整幕正文与各后续新幕组按原章节组顺序重算摘要、事实变更、稀疏进展、`result`、`nearSources` 与主线时钟（固定章界 `fixedFromChapters`，不改作者正文、标题、章号和分章，重算后清掉旧终审状态）；新幕之前的旧格式段沿用旧单章回流，跨界后接新整幕回流。整理失败或残缺时不调用 `commitChapterReflow`，保留原交接和待回流标记。回流与生成共用 `arcContext` 的对齐依据称呼与 `mapArtifacts` 的事实提案复盘，不另建生成作业或复盘目录。

## 3. 存储契约

`StoryRepository` 用文件系统承载全部故事状态，**没有数据库**。目录结构：

```
docs/workspace/stories/
└─ <yyyyMMdd>-story-XXXX/            # 故事目录（序号分配用 CREATE_NEW 语义，并发下仅一方成功）
   ├─ story-bible.json               # 设定集
   ├─ story-meta.json                # 元数据（含 sticky 的完结上限）
   ├─ chapters/                      # 正文
   ├─ .chapter-commit.json           # 章节提交恢复日志（仅在提交中断时存在）
   ├─ story-authoring.json           # 作者维护工作副本（未激活）
   ├─ memory/                        # 摘要、三账本、一致性索引、滚动大纲、质量债、
   │                                 # 伏笔排期/结算、风格统计、审计样本 jsonl、
   │                                 # authoring-context.json（激活的维护版本）、
   │                                 # authoring-history/（按 revision 归档）、
   │                                 # pending-chapter-edit.json、chapter-acceptances.json、
   │                                 # quality-issues.json（作者处置台账）
   ├─ record/run-XXXX/               # 每次运行：章节计划、体检报告等
   └─ checkpoints/cp-<millis>-<ver>/ # 检查点快照（环形保留最近 8 个）
```

保证语义：

| 关注点 | 做法 |
|---|---|
| 崩溃安全 | 所有写操作先写同目录 `.<name>.tmp` 再 `Files.move(ATOMIC_MOVE, REPLACE_EXISTING)`，不支持原子移动时降级普通 move，`finally` 清理残片 |
| 并发 | 以 `storyDir` 为键的 `ConcurrentHashMap<String, ReentrantLock>` 串行化同一故事的写 |
| 路径安全 | 目录名正则校验 + `toRealPath()` 确认落在 workspace 根下且为直接子目录（防符号链接越界与 `../`） |
| **读失败分两档** | 记忆类 JSON 损坏 → 抛 `AppException` **硬失败**（"记忆是续写的唯一依据，静默降级为空等于整体丢失账本与伏笔账"）；观测类文件（job-status、jsonl 样本）损坏 → 告警返回空 |
| 追加型文件 | `audit` / `candidate` / `quality-trend` 三个 jsonl 用 `APPEND`，单行 JSON 崩溃最多丢半行 |

续写时的**锁步校验**（`validateResumeLockStep`）：正文最大章号必须等于摘要最大章号，且 1..N 连续无缺口，否则硬失败——防止在损坏目录上错位续写。

**章节提交是一个事务。** 正文、摘要与派生状态先写入 `.chapter-commit.json`，再按日志落盘，最后删除日志；中断后由 `recoverChapterCommit` 补完。日志写入前记录正文哈希、物理章号与依据文件哈希，重放时任一不符即拒绝覆盖——不把"外部改过的稿"当成自己的中间态。依据指纹（`chapterWorkBasis`）覆盖设定、编辑纪元、摘要、蓝图、伏笔账与正式章号，因此换稿或人工编辑之后旧稿不能再提交。

**整幕提交共用同一恢复日志。** `IStoryRepository.commitArc` 在书锁内先补完旧日志，再写 `.chapter-commit.json` 的 `ARC_COMMIT_V1` 分支（载荷为连续多章正文、各章 `PlanArchive` 兼容归档与一次完整末态 `ChapterCommitState`），随后依次写缺失的目标章节和归档，再一次写连号摘要、一致性索引和本次实际更新的派生数据（质量债、风格统计、指纹等；`stages`、`volumes`、伏笔排期/结算传 `null` 时保持原文件不覆盖），最后删除日志。旧 `CHAPTER_COMMIT_V1` 与 `CHAPTER_REFLOW_V1` 原格式照旧识别恢复。日志守卫保存依据文件改前/目标哈希与各新章正文哈希：恢复时已一致的章节跳过、缺失的补齐，不重复章号；若任何一章已被外部改稿或依据文件变成第三态则硬失败不覆盖。提交前还核对调用方捕获的 `expectedBasis`，幕生成期间作者改过正文或设定则拒绝发布本幕。取消与预算检查停在幕边界，自动检查点只在完整幕边界产生；工作台读取前与续写一样先调用 `recoverChapterCommit`。

**人工保存与记忆重建是两个选项。** 普通保存只落盘正文、写接受记录并推进编辑纪元，**不**新增待回流标记，也不清除已有待办，适合措辞润色。选择「保存并重建记忆」时，保存接口传 `reflow=true`，正文、接受记录和待办先同事务落盘，再复用 `ChapterEditService.reflow` 重建当前章；模型失败或中途退出后仍保留补算凭据。独立入口 `POST /chapters/{no}/rebuild-memory` 也在模型调用前建立/合并待办，不缩短更早待办范围。中间章只立即重建本章，后续关联记忆在续写预载时由 `reflowPending` 按顺序补算，避免一次点击未经说明地重算整本书。编辑纪元按“是否人工编辑”推进，与是否有待办无关：普通保存同样使旧稿失效。

**作者维护与正文分离。** 工作副本 `story-authoring.json` 与执行引用 `authoring-context.json` 是两份文件：保存时先归档历史、再原子替换两份指针，提交前重新核对冻结状态。作者纠正必须仍能对上来源正文（章号 + 哈希 + 连续引文），对不上即拒绝读取——过期纠正混进提示词比停下来更贵。

## 4. 机制清单

按问题域分组。每条格式为：**机制** → 出处 → 要点。

### 4.1 一致性：不让模型"记错"

**三账本 + 证据链**
`model/valobj/LedgerEntry`、`quality/EvidenceMatch`、`memory/ChapterSummaryService`
角色/物品/势力三类账本共用条目结构，按章序滚动合并（后章覆盖前章同名条目状态）。每个条目记录**正文原文引证**与最近章节号，构成"状态出自第几章、哪段正文"的追溯链。

`EvidenceMatch` 是全项目最典型的机械校验：8 档匹配（`exact → normalized → fragmented → phrase-covered → anchored → spread → phrase-partial → no-match`），前 6 档可入账，后两档为"放宽留痕档"（调用方须把档位写回供统计）。降档逻辑是逐级的：整串包含 → 去空白/统一引号后包含 → 省略号分段（各段可定位且最小包围区间 ≤ 正文 50% 或 ≤400 字）→ 按中文标点切短语（≥6 字短语全部命中≥2 条，或单条短语 ≥8 字锚长）。设计原则写在枚举注释里：**"放宽的是表述，不是事实有无"**。

**认知边界（防"未卜先知"）**
`contract/ChapterContract.extractKnowledgeBoundary`
从最近 3 章的角色状态条目里筛出含"知道/不知/怀疑/确认/以为/身份/察觉"等认知特征词的项，后写覆盖先写，渲染成"角色——认知状态"串注入提示词。

**禁泄清单**
`quality/SecrecyViolationPolicy`
对每个谜底关键词在正文里用 `indexOf` 循环计数（不用正则，避免特殊字符问题），任一命中即产出 `dimension=foreshadow, severity=BLOCKING` 的问题项，证据是"关键词×次数"。纯字符串机械校验，不做语义判断——宁可漏报也不误报。

**一致性索引 / 关系轨迹**
`memory/ConsistencyIndexService`、`quality/RelationTrajectoryPolicy`
关系态从摘要的事实项里筛 `RELATION`，同 pair 保留最近一次关系值与章号，按最近更新降序渲染（上限 20 条，超出显示"已封存 N 条"），并要求"改写关系态必须由本章正文事件支撑"。

**时序锚与进度对齐**
`plan/StoryPacing`、`quality/PlanAdherencePolicy`
`latestAnchorYear` 从最新章向前找第一个 `timePoint` 里的 4 位年份；`budgetStartYear` 由大纲段解析取预算起始年。注释明确要求与 `BatchHealthService#addOutlinePacing` **用同一把尺子**——"两边各算各的会出现体检说滞后、规划说无需跳接的口径分裂"。

### 4.2 伏笔：从埋设到清账的完整生命周期

**排期状态机**
`memory/ForeshadowScheduleService`
`PLANNED → PLANTED → PAID`，未在 `plantChapter+2` 章内埋设则 `PLANNED → MISSED`。本章 seed 与窗口内排期项用"精确相等优先、退 LCS≥4 字"配对（一条排期项只认领一个 seed，先到先得）；兑现匹配须状态为 `PLANTED` 且意图相似度 ≥4 字。跨版本按归一化 intent 去重展平。

**动态权重**
`memory/ForeshadowPriorityService`
`score = importance×10 + 滞留章数×5`，**纯函数**——可从摘要确定性重算，零新增存储。阈值 60=软（推荐回收）/ 80=硬（计划必须逐条评估）/ 100=熔断（冻结为未填）。**主线核心（importance=5）永不熔断**：实测第 11 章被熔断的正是主线谜题，冻结会让写手失去主线悬念上下文，因此封顶在硬级。分数只决定关注强度，**回收执行权始终归规划层按剧情相关性判断——绝不强排（防注水）**。

**清账与结算**
`memory/ForeshadowSettlementService`、`quality/ForeshadowSpanPolicy`、`quality/ForeshadowSettlementPolicy`
卷末清账裁决，区分"真兑现/静默兑现/弃置"，弃置需记录理由；跨度类指标只统计已声明兑现义务的条目，并在样本被掏空时把"寿命指标"标记为不可信——**防止"指标消失"被误读成"伏笔变健康"**。

### 4.3 正文质量：机械门禁

**15 个质量策略**（`quality/*Policy`，该包共 21 个类）
章节长度、标题、内容密度、对白比例、段落结构、悬念阶梯、地点轨迹、关系轨迹、计划遵循、禁泄、风格违规、疲劳模式、已用模式、伏笔跨度、伏笔结算、出口条件。

其中两个值得单独说：

- **`SuspenseLadderPolicy`**：把计划回填的 `suspenseBeat` 解析成悬念档位下标（容忍"1. 档位原文""档位原文（解释）"等写法，**出现歧义宁可判 -1 不通过**），检测档位倒退（"产生怀疑又被自我否定圆回"）、连续 ≥3 章同档停留（主线原地）、相邻章描述逐字相同。同一停留段只报一次。
- **`PlanAdherencePolicy`**：覆盖率 = 可检出事件数/有效事件数。单条事件先剥掉括号内的执行提示（"回收第N章埋设的XX"不要求字面落入正文），再算正文与事件的**最长公共连续子串**（一维滚动 DP），≥4 字即视为覆盖。覆盖率 <0.6 时注入"计划覆盖预警"块，且措辞明确要求审校"本核对按词面匹配，可能误报，**严禁为凑数捏造问题**"。

**疲劳词表与情节黑名单**
`quality/FatiguePatternCatalog`、`quality/UsedPatternPolicy`
词表加载 classpath `assets/config/fatigue-patterns.txt`（`[category]` 分节为 adverb/eye/body/extra 四桶），文件缺失或解析为空则回退内置词表（60+ 中文套话）并告警。单章门禁与跨章统计**共用同一份词表**，避免两处硬编码漂移。

`UsedPatternPolicy` 不依赖语义理解，靠结构化标注统计：按 `placePoint`（回退 `timePoint`）聚合舞台复用次数、同（舞台×章型）组合连用、角色作为冲突发起方次数（21 个冲突动词词表）、能力展示章数。回看窗口正文 5 章、规划 10 章——注释记录了实测原因：5 章窗口看不到 8–16 章的重复史。输出是给模型看的"已用情节模式·本章必须避开"文本块。

**审校、轻精修与修订闭环**
`audit/ChapterAuditService`、`revise/ChapterReviseService`、`revise/ProseScalpelService`
初稿若命中机械节奏或解释腔信号先经一次信号门控轻精修（刮油刀），随后进入审校 → 修订（最多 2 轮，支持 patch 模式）→ 复审闭环。

### 4.4 候选盲评：对抗自我偏好

`candidate/ChapterCandidateService`、`candidate/CandidateSampleService`、`quality/QualityGate`
审校"低置信通过"（MINOR 残留或经过修订才闭环）的章，用**第二个模型族**整章重写为挑战者，机械排序 + 盲评二选一；挑战者复审不过则自动回退原稿——**保证闸门拒绝率不升**。

重写与评审走独立场景配置（`scene-models.chapter-rewrite` / `chapter-judge`），使得"写手"与"评审"分属不同模型族，避免自偏好。只有单一模型族时需把 `candidate.enabled` 置为 `false`。

### 4.5 记忆与提示词装配

**分层记忆前缀 + 总预算**
`prompt/PromptBudgetGuard`、`model/valobj/properties/PromptBudgetProperties`
前缀由 8+ 块拼成，每块有独立封顶，但**封顶之和会随块数增长击穿模型输入窗口**，所以有总额约束 + 淘汰次序。关键设计：

- `PrefixBlock` 枚举携带 `priority` 与 `truncatable`；**渲染顺序 = 入参顺序，淘汰次序 = priority，两者分离**——超预算只影响谁被丢，不影响谁在前。
- 可截断块可截到分段边界（剩余 <200 字则整块弃）；`SECRECY_GUARD` **标记为不可截断**（逐字扫描同源，截断会静默丢词），放不下就整块弃并在日志点名"依赖下游兜底"。
- 同一场景内重复 label 直接 **fail-fast**（重复 label 会让同一块渲染两次，击穿预算不变式）。
- 日志强制自洽：合计 = 块内容字 + 分隔字，且逐块清单之和恰等于块内容字，便于脚本对账。
- 两个独立预算：正文前缀 18000 字符、计划输入段 20000 字符。裁剪触及核心块或丢了不可截断块时升 WARN，措辞是"**回查块膨胀来源，而非直接调大上限**"。

**章节目标窗口化**
`prompt/ChapterGoalWindowPolicy`
按下一待写章号裁剪章节带目标（回看 3 章、前瞻 40 章），解析"卷（`||`）→ 带（`；`）→ 章号区间"；结构不认识或缺章号区间一律 fail-soft 返回原文并追加"已按进度窗口化"注记。

**动态参考资料（skill 式按需注入）**
`prompt/reference/DynamicReferenceService`、`VectorReferenceRetriever`、`LlmReferenceSelector`
两种模式：`vector` = 向量语义检索（命中点按文件名聚合去重，低于 `minScore` 丢弃）；`llm` = 把索引（文件名|标题|简介）交模型挑选，返回结果经索引白名单过滤。带 LRU 缓存（key 含索引哈希，索引更新即失效）。

**失败语义刻意不对称**（这是重点）：向量模式任何失败（欠费/鉴权/向量库/网络）→ 抛异常**终止作业**，注释写明"不降级 LLM 选择，静默降级会让作业在低质量注入下跑完"；而 LLM 选择模式失败 → 返回空列表不阻塞。

**跨章记忆**
`memory/StoryMemoryService`、`ChapterMemoryService`、`StyleStatService`
摘要/账本/设定分集合索引到 Qdrant，按相似度检索（`top-k`、`min-score`、字符预算贪心累计）。向量检索失败时章走"无检索唤醒"，并由体检指标 `recallDegradedShare` 统计占比。

### 4.6 作业：长跑与无人值守

**预算熔断**
`job/LlmBudgetFuse`
网关用 MDC 中的 `trace-id` 找到作业，将供应商上报的 token 累加到 `GenerationJob.tokensUsed`。同一作业的并发回调同步累加，日志写入失败也会计数。达到硬上限后，规划、写作或审校在下一处预算检查停止，续写从已提交章节恢复。默认预警线为 120 万 token，硬上限为 250 万 token。

主编轻精修（`story.prose-scalpel.enabled`，默认开启且带信号门控 `gate-by-signals=true`）仅在初稿命中机械套话/解释腔信号时串行执行一次：跳过时零额外请求，设有预算硬上限时先校验预算再调用；原逐段并行建议链路与专属线程池已全面下线。

**错误分类**
`armory/llm/LlmErrorClassifier`
7 类错误分别标记同模型重试和换模型的适用性。分类器识别异常类型，并匹配前 8 层异常消息中的供应商错误码。正文、摘要和审校在网关返回不可重试的错误后结束本轮调用。取消、中断和本地拒绝向上传递。

**降级链**
`armory/llm/ModelFallbackChain`
"主模型 → 场景备选 → default 备选"有序去重，**硬上限 3 个**（防一条长链一次失败烧掉整串费用）。备选模型复制主模型的全部参数（maxTokens/temperature/enableThinking/baseUrl/apiKey/completionsPath），只替换模型名。网关逐链尝试，**唯一不降级的是 `CONTENT_POLICY`**。选型原则是备选尽量**跨模型族**——免费档/上游拒绝常按模型计量，同族备选可能共享同一份额度而一起失败。

**无人值守续批**
`job/RunPlanService`
开启时必须有有效的总章数目标或最大批数。每次手动提交建立新的预算范围，自动子作业累加前批用量。没有新增章节、存在待处理交付、达到上限或触发预算熔断时停止。续批与工作台使用同一份批末报告，短批次向前补到 5 章。全书不足 5 章时记录 `INSUFFICIENT`。默认只在首批消费手动提交的创作要点。

`decide(chaptersDone, batchesDone, health)` 是**纯函数**，依序判停：开关未开（默认 false）→ 达标 → 批数上限 → **批末体检等级 ≥ 停机阈值**。`parseStopLevel` 对无法识别的配置值一律取最保守的 `CRITICAL`（宁可能多跑不误停）。续批子作业在**当前作业终态之后**投递，异常 fail-soft——"续批失败不会把一批成功的成果标成失败"；达标判定以磁盘实际章节文件数为准，不信内存计数。

**检查点/回滚**
`armory/CheckpointService`
快照采集"≤chapterCount 的正文 + memory 全部记忆文件（含**伏笔排期表**）+ bible"。排期表进快照是必须的：丢失会让 seed 的 `scheduledPayoffChapter` 变成悬空引用。按 `cp-<millis>-<version>` 命名，**环形保留最近 8 个**。回滚 = 锁内按 manifest 整份还原 → 裁剪超出章号的正文 → 重建向量索引（fail-soft）。回滚后正文/摘要/蓝图/账本回到同一时点，续写锁步校验天然通过。

### 4.7 质量债

`memory/QualityDebtService`
每章审校后按 `dimension` 集合比对旧债：同维度复发 → `cleanStreak=0`（债自然续期）；连续 **2 章**无同维度复发 → 核销（与回灌窗口对齐，一笔债最多注入 2 次）。**dimension 缺失的债永远不核销、也不累计 streak**——"无验证信号不伪造结论"。必须在记入本章新债**之前**调用，避免"本章问题与自身比对"。核销后同类问题复发会随新章债务再次进入回灌，系统自愈。

### 4.8 校准与评测

`audit/AuditSampleService`、`audit/AuditPromptVariant`
- **失败样本回流**：把"修订循环耗尽仍未解决的 BLOCKING"连同最终正文、章节计划、账本提示词、伏笔清单以单行 JSON 追加到 `memory/audit-runtime-samples.jsonl`，`attemptCount` 记录修订轮数。观测性文件全程自吞异常。
- **A/B 变体通道**：`AuditPromptVariant` 的 A 分支与生产行为逐字一致，B 为实验分支，通过系统属性 `audit.prompt.variant` 切换——不设属性时恒为 A，"开关默认无害、不构成运行时行为分歧"。
- **离线评测框架**：`novel_factory-infrastructure/src/test/.../calibration/` 6 个类 1428 行，由系统属性开关控制（`-Daudit.eval=true` / `-Daudit.calibration=true` / `-Deval.blind=true`），包括审校校准、跨系统盲评、运行时采样。

### 4.9 一键设定集

`draft/SettingDraftService`
10 字段设定集，`FIELDS` 字段描述表**一处声明同时驱动**四件事：请求/响应键集合、提示词里的中文字段名、"哪些字段已有值"、锁定字段回填。重试纠错区分两种失败——`parseFailed`（JSON 未解析）与 `missing`（解析成功但字段空）——第二次尝试追加的纠错指令不同（"笼统说输出不合法会让模型去改格式而漏掉真缺的内容"）。

`lockNonTargetFields` 在模型输出后机械回填非目标字段，这就是"**只重生成大纲不会顺手改掉世界观**"的机制；`targets` 含未知字段名直接报错，防"点了重生却什么都没变"。

### 4.10 人物状态投影

`memory/CharacterStateProjector`
三账本只记"当前状态"，回答不了"这个人是否知道某件事、答应过什么、打算做什么"。摘要因此额外携带 `characterEffects`：认知（KNOWLEDGE）、信念（BELIEF）、目标、决定、意图、行动与承诺各自独立。身份、章号与稿件哈希由代码绑定，模型只提供语义字段。

重建按章序重放：证据必须在正文中定位、状态迁移必须合法（终态不自动重开）、同一事项同章不得歧义；未通过的条目转 `pendingCharacterEffects`，不进权威状态。认知与信念分开——**信念可以错误，不自动构成世界事实矛盾**；被要求不等于答应，打算不等于履行。旧摘要没有该字段时不参与重建，行为与引入前一致。

### 4.11 场景契约与因果核验

`plan/ScenePlanPolicy`、`plan/SceneCausalityPolicy`、`plan/PlanCausalityReviewService`
计划可选 `schemaVersion=2` 的 `scenes`：场景是唯一生成源，章级 `characters`/`keyEvents`/`dialogueScenes` 由系统派生，禁止双份独立生成。旧计划（`schemaVersion` 为 null）继续按原事件清单执行，不做反推转换——把事件清单反推成场景等于凭空补造意图与阻力。

`SceneCausalityPolicy` 只校验已声明因果数据的身份与结构，不调模型、不判语义真假，也不为静场或独处场景补造对白与代价。`PlanCausalityReviewService` 逐场景核验结果所依赖的前提，三态由配置决定：`OFF` 完全不调用；`OBSERVE` 只记日志不回灌写手（观察态诊断一旦变成写作指令，等于用未验证的判断改变剧情）；`ENFORCE` 才驳回。`ISSUE` 必须绑定 `factId`/章号/正文哈希/连续引文；`UNKNOWN` 表示证据不足，既不算通过也不算违规。

### 4.12 书内创作维护与品质处置

`armory/authoring/*`、`quality/QualityIssueService`
作者维护与生成分开：工作副本 `story-authoring.json` 与执行引用 `authoring-context.json` 是两份文件，保存必须携带预览哈希——候选版本按预览当时的正文依据算出，直接写会让"作者看到的"与"落盘的"分叉。作者纠正必须绑定来源章号、正文哈希与连续引文；对不上即拒绝读取。

品质问题是作者对已生成问题的独立记账，与生成侧质量债分开：处置不改正文、不改质量债、不参与生成依据。**当前版本缺少历史稿与候选稿的保真比对，复核一律返回"未确认"且不调用模型**——无法区分"问题已解决"与"改动了未授权内容"时，认定解决等于用未验证结论覆盖质量债。

## 5. 跨切面设计原则

把上面这些机制抽象一下，贯穿全项目的取舍是这几条：

**5.1 能机械校验的，绝不上 LLM。**
证据链（8 档匹配）、禁泄（逐字扫描）、计划遵循（LCS）、重复用语（词表统计）、悬念档位（下标解析）——全部可复算、可对账、无随机性。凡"模型觉得像"的地方都退回到可验证的字符串/结构化判定。**放宽的是表述，不是事实有无。**

**5.2 失败语义逐处设计，不搞统一降级。**
- 硬失败：记忆文件损坏、向量资料检索失败、续写章号不连续 → **终止**，拒绝在低质量状态下继续跑完
- 静默降级但**留痕**：向量检索失败走"无检索唤醒"，由 `recallDegradedShare` 统计；LLM 选资料失败返回空
- fail-soft：预算熔断、检查点重建索引、自动续批、观测性文件写入 → 异常不反噬主流程
- 不降级：`CONTENT_POLICY` 错误不换模型重试

**5.3 状态尽量做成纯函数或状态机。**
伏笔权重与续批决策是纯函数（零新增存储、可确定性重算）；写作模式、伏笔排期、质量债、完结上限都是显式状态机，而不是散落的布尔标志位。

**5.4 让"不祥的沉默"变成可见的指标。**
样本不足时指标会被标记为不可信而不是报 0（"指标消失"与"变健康"长得一模一样）；降级必须留痕（`recallDegradedShare`、`auditVerifyDegradedShare`、`fallbackModeShare`）；不可截断块被丢弃要在日志点名。**任何静默的降级都被视为缺陷。**

**5.5 长跑要可中断、可回滚、可续写。**
预算命中在章边界停（不留半截章）、逐章检查点与原子提交、续写前锁步校验、续批失败不影响已成功批次。
