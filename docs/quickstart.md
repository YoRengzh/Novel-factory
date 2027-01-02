# 快速开始

从零到跑出第一批章节，大约 10 分钟。本文档按"**最少准备什么 → 怎么启动 → 怎么用 → 出问题怎么办**"排列。

- [1. 你需要准备什么](#1-你需要准备什么)
- [2. 启动](#2-启动)
- [3. 配置密钥](#3-配置密钥)
- [4. 打开工作台](#4-打开工作台)
- [5. 创建第一个故事](#5-创建第一个故事)
- [6. 看批末体检](#6-看批末体检)
- [7. 调模型（可选）](#7-调模型可选)
- [8. 补充自己的资料与文风（可选）](#8-补充自己的资料与文风可选)
- [9. 启用向量增强（可选，推荐）](#9-启用向量增强可选推荐)
- [10. Docker 部署](#10-docker-部署)
- [11. 排错](#11-排错)

---

## 1. 你需要准备什么

| 档位 | 需要准备 | 能得到什么 |
|---|---|---|
| **必需** | JDK 17+ / Maven 3.9+，以及**一个 LLM 端点的 API Key**（OpenAI 兼容 / Anthropic / OpenAI Responses 协议均可）或符合条件的 ChatGPT 套餐授权 | 全流程可跑通，文件侧记忆（三账本/摘要/伏笔排期/一致性索引/批末体检）一个不少 |
| **推荐** | 上面那个 Key + **embedding 模型 API Key** | 向量增强：跨章记忆的语义唤醒 + 动态参考资料按需注入（向量库已内置，无需另装） |

用 DashScope 的话，对话与嵌入可以是同一把 Key（默认配置里 `embedding-api.api-key` 就回落到 `LLM_API_KEY`）。主聊天模型也可在启动后进入「设置 → 认证方式 → Continue with ChatGPT」完成浏览器授权；该授权不覆盖 Embedding。要分开配置见 [§3](#3-配置密钥)。

向量库**已内置**（v0.2 起）：向量随故事目录落盘，零外部依赖，这一档什么都不用装。进阶用户如需切换外部 Qdrant，见 [§8](#8-启用向量增强可选推荐)。

## 2. 启动

```bash
git clone https://github.com/YoRengzh/Novel-factory.git
cd Novel-factory

# 打包（首次约 20 秒，不需要预先安装任何模块）
mvn -pl novel_factory-app -am clean package -DskipTests

# 启动
java -jar novel_factory-app/target/novel_factory-app.jar
```

看到 `Started Application` 就成了。**这条命令从零开始就能跑**——`-am` 会把 6 个模块一起构建，不需要先 `mvn install`。

> 开发时想反复重启（改代码不重打包）：先 `mvn install -DskipTests` 装齐模块一次，之后用
> `mvn -pl novel_factory-app spring-boot:run`。
>
> 注意 `mvn -pl novel_factory-app -am spring-boot:run` **不可用**：`-am` 会把根聚合 pom 拉进反应堆，`spring-boot:run` 在根 pom 上先执行一次并因找不到主类而失败。

跑测试套件（1114 个用例，1~2 分钟）：

```bash
mvn test
```

## 3. 配置密钥

**二选一**，改完重启生效。

### 方式 A：环境变量（最快）

```bash
# Linux / macOS
export LLM_API_KEY=sk-你的密钥
export LLM_BASE_URL=https://dashscope.aliyuncs.com/compatible-mode   # 可选，不设则用这个默认值

# Windows PowerShell
$env:LLM_API_KEY="sk-你的密钥"
```

环境变量是**当前终端会话级**的，关掉终端就没了；长期使用建议方式 B。

### 方式 B：本地覆盖文件（持久，推荐）

```bash
cp config/application-local.example.yml novel_factory-app/src/main/resources/application-local.yml
```

然后编辑该文件，**只改 `api-key` 一行**即可。示例文件里其余项都是注释状态，需要时再放开。

这个文件被 `.gitignore` 排除（`application-local.yml` / `*.local.yml`），可以安全放密钥。加载方式是在 `application-dev.yml` 里以 `optional:classpath:application-local.yml` 导入的——排在默认值之后，所以它能覆盖 `novel-generation.yml`；文件不存在也不报错。

> ⚠️ 一个真实的坑：Spring 的 `${VAR:default}` 只在变量**不存在**时用默认值，**变量存在但为空字符串时会用空值**。所以本地覆盖文件里**一行都不要留空**——不想改的项请保持注释状态，否则会把你从环境变量或默认值来的配置盖成空。

### 两个 Key 分开配置

默认 `embedding-api.api-key` 与 `base-url` 是写死的（不读 `LLM_BASE_URL`），所以换供应商或想用不同的 Key 时必须显式覆盖：

```yaml
story:
  module:
    embedding-api:
      base-url: https://your-provider.example.com/v1
      api-key: sk-嵌入模型的独立密钥
```

> 换 embedding 模型**必须重嵌**：维度相同**不代表**向量空间兼容，旧向量必须整体作废重建。

## 4. 打开工作台

浏览器打开 **http://localhost:8080**（前端随 jar 同源提供，不需要另起静态服务器）。

工作台有六个页签，依次为 `01 生成` / `02 小说库` / `03 索引管理` / `04 资料配置` / `05 项目模型设置` / `06 设置`。

## 5. 创建第一个故事

在 **01 生成** 页：

<img src="images/workbench-create.png" width="640" alt="创建新故事">

1. **一键生成设定集**（可选但推荐）：点几个题材标签，点「一键生成设定集」，AI 会产出一份设定集并回填下面的表单。只对大纲不满意时，用「只重生成大纲」单独重写它，其余字段不动。

   <img src="images/workbench-setting-draft.jpeg" width="640" alt="一键生成设定集">

   有两层"保持"机制，避免重生成时把已经改好的东西顺手改掉：**风格 / 目标人群 / 基调 / 视角** 四个字段只要你已经定稿，重生成时会作为"用户已定偏好"上报，模型不会去动它们；其余字段则由请求里的重生成范围显式限定。

2. **填基本设定**：小说名称（必填）、题材、风格、视角、目标人群、世界观、主人公、故事大纲。

   可点常用题材，也可自行填写或组合。题材用于选择相应文风；没有专属文风的题材使用通用文风，不额外注入通用情节范例。

3. **本次生成章数**：默认 5 章。**全书总章数（上限）** 留空则由设定集给建议值——注意这个上限一旦写入就是 sticky 的，之后只能下调不能抬高（完结保护）。

4. 点 **开始生成**，作业进入队列。页面上的作业状态卡会持续轮询进度，逐章落盘，中途失败可从已完成章续写。

   **生成模式与小幕按章交付（当前落地语义）**：

   - **新书默认使用 `MINI_ARC` 整幕连写并按章交付**。开写前将模式保存到 `story-meta.json`，未设上限也会保存。续写沿用原模式。旧书缺模式时，只有存在已提交的小幕记录才能自动恢复为小幕，其余沿用 `LEGACY` 逐章流程。
   - **「本次生成章数」仍是交付章数而不是幕数**：小幕模式下一幕先写一段构想，按自然段切出若干章。若一幕自然只写出一章、本批还差章数，会从实际落点再排下一幕凑足交付章数；若一幕自然切出的章多于本轮上限（本批剩余、全书上限剩余或下一个作者未来设定生效章之前），只合并相邻过短片段，**不裁正文**也不超额交付。达到本批章数不等于故事完结。
   - **每幕模型调用**通常包括排戏、正文、整理。选材和底稿筛选按需执行。相关人物带明确禁令时，排戏和最终正文各加一次核对。金手指使用间隔仅供排戏和写作参考。系统按最终章界核对引文，缺少引文也可继续生成。
   - **补做末幕终审**适用于开启审校并已达到章数上限的小幕书。终审中断后，在书籍工作台点击“补做末幕终审（调用模型）”，只核验已提交的末幕。若正文与记录版本不符，先完成改稿回流。
   - **自动续批**默认关闭。开启前请设置目标章数或最大批数。创作要点默认只用于本批，设置 `story.run-plan.carry-creative-notes: true` 后才会传给自动续批。批末体检会标明样本章号，少于 5 章时向前补足，全书不足 5 章会显示“样本不足”。
   - **工作台展示**：小幕面板显示最近实写章区间、本幕回顾、落点时间、相关实写进展和当前有效设定（含来源章），不再显示预计跨度、结束信号或「尚未收束」；老格式小幕记录仍按原字段展示。人工修改新幕中一章并重建记忆时，正文、标题和分章不变，该幕及后续受影响各幕的摘要与事实按原章节组重算。

生成过程中可以随时看 **运行观测（量化日志）** 卡片，它汇总 `llm-usage.jsonl`：调用次数、失败率、token 总量、耗时分布，以及按模型的调用分布。

<img src="images/workbench-observability.jpeg" width="620" alt="运行观测">

## 6. 看批末体检

小幕（`MINI_ARC`）书使用精简体检口径 `assessMiniArc`（单幕最大切章数、低密度/超长章、未结质量债、对白与大纲节奏等适用指标，不套用旧版地点轨迹、过渡章章型、阶段蓝图或伏笔账本指标，结果同步落盘至 `generation-records/run-XXXX/health-report.json`）；进度、自动续批和停止判断都按**已提交章数**而非幕调用数计算。旧版（`LEGACY`）批次体检如下——30 项量化指标，每项三列（当前值 ｜ 目标含历史基线 ｜ 明细），级别 OK / WATCH / DEGRADED / CRITICAL，尾部给可执行建议：

```text
OK      账本完整度       94.06%（目标 ≥90%） ｜ 严格 523 / 放宽 47 / 挂起 11
OK      对白轮次密度     22.50次/千字（目标 ≥9）
WATCH   候选选优触发率    52%（目标 ≤30%） ｜ 触发 39 / 65 章
DEGRADED 进度对齐        7段（目标 ≤1 段） ｜ 第 65 章按大纲应处【61-70章 2009年/11岁】段
建议：进度滞后约 6 年：……两条出路：①规划层加速（跳月/压缩日常）；
②承认慢节奏，重排大纲章段预算。不应长期维持现状——路标与正文漂移会越滚越大。
```

报告在作业状态卡里内嵌渲染，落盘在故事的 `record/run-XXXX/` 下。

**每条 DEGRADED 都对应一个可执行的下一步**，这是用它调参的入口。几个值得记住的指标：

| 指标 | 什么时候该警惕 |
|---|---|
| 无检索唤醒章数占比 | >0 说明那几章是在**没有跨章记忆**的情况下生成的（向量链路在抖，或没配 embedding Key） |
| 修订验证未跑成占比 | >0 说明有 BLOCKING 结案是**未经验证**的 |
| 候选选优触发率 | 长期 >30% 说明初稿质量不稳定，值得先查提示词而不是加候选 |
| 伏笔未标注占比 | 偏高时**跨度类指标不可信**——样本已被掏空 |
| 进度对齐 | 路标与正文漂移，越拖越难补 |

## 7. 调模型（可选）

在 **05 项目模型设置** 配置各场景模型，在 **06 设置** 配置全局接入。保存后即生效。

<img src="images/settings-model-matrix.jpeg" width="700" alt="场景模型矩阵">

- **模型接入设置**：全局 base-url / api-key / 模型 / 最大输出 token；接口协议可选 OpenAI 兼容 / Anthropic / Responses。
- **中转站管理**：登记多个供应商（含 Anthropic 协议站），「获取模型」一键拉取模型列表，之后全局/场景/兜底的模型输入框都能从下拉里选。
- **资料检索方式**默认使用 LLM 索引选择。配好下方的 Embedding API Key 后，可以切换到向量语义检索。
- **向量检索分区**：embedding 的独立地址、密钥、模型、维度（按调用重建客户端，改完立即生效）。
- **场景模型矩阵**支持为表中场景指定模型与采样参数。一键生成设定集使用「模型接入设置」里的全局模型。

场景与默认模型（`novel-generation.yml`）：

| 场景 | 默认模型 | 温度 |
|---|---|---|
| 阶段蓝图 `stage-blueprint` | deepseek-v4-pro | 0.7 |
| 章节计划 `chapter-plan` | qwen3.8-max | 0.5 |
| 人物决策设计 `character-design` | qwen3.8-flash | 0.3 |
| 章节正文 `chapter-content` | glm-5.2 | 0.8 |
| 章节审校 `audit` | qwen3.7-plus | 0.1 |
| 主编轻精修（刮油刀）`paragraph-audit` | qwen3.8-flash | 0.1 |
| 章节修订 `revise` | qwen3.7-plus | 0.4 |
| 章节重写 `chapter-rewrite` / 评审 `chapter-judge` | qwen3.7-plus / qwen3.8-flash | — |

调参细节、降级链与避坑清单见 [模型与成本](models-and-costs.md)。

## 8. 补充自己的资料与文风（可选）

在 **04 资料配置** 管理参考资料和文风。

- **我的参考资料**：填本地 md/txt 文件路径即可导入（复制进 `data/references/`，源文件之后移动删除都不影响）。
  新资料与内置 58 篇同等待遇——进向量索引、被按需检索注入对应场景。命名决定被哪些场景检索到：
  `plot-structure-*` 归结构模板（计划/蓝图），`seed-*` 归题材设定（设定集），其余归写作技法（正文/审校）。
- **文风**：内置四篇（通用/玄幻/言情/悬疑），可编辑覆盖；科幻/末世/无限流/都市/异能等题材本无专属文风，编辑后即首次拥有。

保存后下一批作业即生效，无需重启或重新打包。

## 9. 启用向量增强（可选，推荐）

向量库已内置（随故事目录落盘，零外部依赖），开启增强只需补齐"变向量"的一侧——embedding：

1. 在 **06 设置 → 向量检索分区** 填写 Embedding 的 Base URL 和 API Key。也可通过本地配置文件填写，见 [§3](#3-配置密钥)。
2. 用本地覆盖文件改的，重启应用生效

**没配 embedding Key 也完全能跑**：系统以"无向量增强"模式运行，文件侧记忆承载全部功能。区别会在批末体检的「无检索唤醒章数占比」上显形——它明确告诉你哪几章是裸跑的，不会静默降级。

### 进阶：切换外部 Qdrant

内置库覆盖单机场景；要多端共享向量或已有 Qdrant 实例时，用本地覆盖文件切换：

```yaml
story:
  vector-store:
    mode: qdrant
    host: localhost
    port: 6334        # gRPC；6333 是 REST/dashboard
```

关于版本：Qdrant 客户端版本与服务端差得较多时启动会打兼容性告警（例如客户端 1.14 对服务端 1.19）。这个告警不影响启动，但**如果检索行为异常，请把服务端换成与客户端同大版本、小版本差 ≤1 的版本**（或相应升级客户端依赖 `io.qdrant:client`），再重新索引。

## 10. Docker 部署

```bash
# 1) 先打包
mvn -pl novel_factory-app -am clean package -DskipTests

# 2) 构建镜像
cd novel_factory-app && ./build.sh && cd ..

# 3) 起容器（脚本会挂载数据目录，并透传 LLM_API_KEY）
export LLM_API_KEY=sk-你的密钥
bash docs/dev-ops/app/start.sh
```

工作台在 **http://localhost:8080**。两个数据目录被挂载出来——`data/`（日志）与 `docs/workspace/`（故事仓库），**不挂的话容器一删，正文与三账本全丢**。

停止：

```bash
bash docs/dev-ops/app/stop.sh
```

## 11. 排错

| 现象 | 原因与处理 |
|---|---|
| `Could not find artifact cn.novel.yonren:novel_factory-*` | 用了不带 `-am` 的 `mvn -pl novel_factory-app ...`。要么加 `-am`，要么先 `mvn install -DskipTests` |
| `Unable to find a suitable main class` | 用了 `mvn -pl novel_factory-app -am spring-boot:run`。见 [§2](#2-启动) 的说明，换命令 |
| `http://localhost:8080` 打不开 / 404 | 端口被占用，或前端资源缺失。正常启动日志里应有 `Adding welcome page: class path resource [static/index.html]` |
| 生成作业失败：缺少密钥 / 401 | `LLM_API_KEY` 没传到运行进程（环境变量是会话级的），或本地覆盖文件里 `api-key` 留了空 |
| 批末体检「无检索唤醒章数占比」很高 | embedding 没配对；若切换了外部 Qdrant，检查服务是否在跑。看日志里 `RECALL_DEGRADED` 的归因 |
| 候选盲评每章都失败 | 只配了一个模型族。把 `candidate.enabled` 置为 `false` |
| 换过 embedding 模型后检索质量异常 | 换模型必须**重嵌**——维度相同不代表向量空间兼容 |
| 想确认知识库/账本落在哪 | `docs/workspace/stories/<yyyyMMdd>-story-XXXX/`，全是可读 JSON，可以直接 git diff |

先看日志：控制台之外还有 `data/log/log_info.log` 与 `data/log/log_error.log`。前缀预算、降级归因这类信息都是按关键字打点的，可以直接 grep（如 `前缀预算`、`RECALL_DEGRADED`、`AUDIT_VERIFY_DEGRADED`）。
