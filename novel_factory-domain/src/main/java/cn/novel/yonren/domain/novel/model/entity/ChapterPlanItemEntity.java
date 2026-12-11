package cn.novel.yonren.domain.novel.model.entity;

import cn.novel.yonren.types.enums.ChapterType;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChapterPlanItemEntity {
    //章节号
    private Integer chapterNo;
    //标题
    private String title;
    //实现目标
    private String goal;
    //角色
    private List<String> characters;
    //关键事件
    private List<String> keyEvents;

    /**
     * **对话承载事件的声明**：把本章 keyEvents 中由 ≥2 个人物**当面对话/冲突/协作**
     * 承载的那几条**逐字复制**到这里——normal/climax/finale 章 ≥2 条、transition 章 ≥1 条。
     *
     * 为什么需要独立字段：keyEvents 是自由文本，事件的性质（有戏可演 / 单人独处）
     * 不在结构里，机械校验无法仅从事件数量判断人物互动是否成立。
     * 声明是**可机械核验**的契约：见 {@code ChapterPlanChecks.validateDialogueCarriage}——
     * 逐字命中 keyEvents、匹配事件写到 ≥2 个人物全名、单人事件不得过半；不达标驳回重规划一次。
     *
     * 消费方仅规划层闸门（写手/节拍/审计只见 keyEvents，声明是它的子集，无需重复下达）。
     * 老数据为 null：新计划缺声明计违规，老计划不回溯（闸门只在生成时跑）。
     */
    private List<String> dialogueScenes;
    //结尾悬念
    private String endingHook;
    // 本章时间推进声明（时序锚）：唯一合法的年龄/时间推进通道——写手据此渲染锁定锚，
    // 审计据此判"推进与声明不符"。格式自由文本（如"推进 2 周，至 XXXX 年 10 月下旬"）
    private String timeAdvance;
    //章节类型：normal 普通 / climax 高潮 / finale 卷末
    private ChapterType chapterType;

    /**
     * **本章结束时核心悬念所处的档位**：必须**逐字取自**阶段蓝图的
     * {@code suspenseLadder}（由蓝图针对本书生成，见 {@code StageBlueprintEntity.suspenseLadder}）。
     *
     * 悬念档位用于区分主线推进与仅有内心评价变化，避免抽象变化掩盖原地循环。
     * 档位是**有序枚举**，机械比较负责防缺失与倒退，不能仅凭同粗档断言语义停滞。
     *
     * 校验见 {@code ChapterPlanChecks.validateSuspenseAdvance}：有蓝图逐字对表、去标签后非重复的
     * {@code mainLineAdvance} 时允许连续同档；无可核验细推进时保留原重复与三章同档门禁。
     */
    private String suspenseBeat;

    /**
     * **本章落地的主线推进**：逐字取自阶段蓝图的
     * {@code StageBlueprintEntity.mainLineByChapter} 中对应章号那条。
     *
     * 与 {@link #suspenseBeat} 的分工（两个维度，不可互相替代）：
     *
     *   · {@code suspenseBeat}：纵向——"本章结束时核心悬念走到第几格"，须逐字取自档位表
     *       （{@code SuspenseLadderPolicy.resolveIndex} 靠前缀匹配定位），故**不宜再往里塞附加文字**；
     *   · {@code mainLineAdvance}：横向——"这一章主线做了什么"，逐字取自蓝图的章级推进。
     *
     *
     * 存在的意义：档位表 3-6 档覆盖 5-80 章，多章共用同一档是常态，
     * 单靠档位无法区分相邻两章；本字段让"每章各自推进了什么"成为**可机械校验**的东西
     * （缺章 / 未落地 / 相邻雷同三类违规）。老数据为 null，校验跳过。
     */
    private String mainLineAdvance;

    /**
     * 计划契约版本：null/1 为旧事件清单形态，2 表示 {@link #scenes} 是权威场景。
     * 旧计划不回溯转换——把事件清单反推成场景等于凭空补造意图与阻力。
     */
    private Integer schemaVersion;

    /**
     * 权威场景序列（v2）。场景是唯一生成源，{@link #characters}、{@link #keyEvents} 与
     * {@link #dialogueScenes} 只是它的兼容派生视图，由 {@code ScenePlanPolicy.normalize} 刷新，
     * 不允许与场景各自独立生成。
     *
     * <p>旧计划该字段为 null，读取与执行沿用原事件清单语义。
     */
    private List<cn.novel.yonren.domain.novel.model.valobj.plan.ScenePlan> scenes;

    /**
     * 章间承接与开尾姿态契约（全题材通用）。
     * 旧计划为 null 时安全回退原有 {@link #timeAdvance} 逻辑。
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private cn.novel.yonren.domain.novel.model.valobj.plan.ChapterContinuity continuity;
}
