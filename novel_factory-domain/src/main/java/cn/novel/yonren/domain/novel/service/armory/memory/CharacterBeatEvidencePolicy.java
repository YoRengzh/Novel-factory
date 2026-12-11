package cn.novel.yonren.domain.novel.service.armory.memory;

import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity;
import cn.novel.yonren.domain.novel.model.entity.ChapterSummaryEntity.*;
import cn.novel.yonren.domain.novel.model.valobj.character.CharacterEffect;
import cn.novel.yonren.domain.novel.model.valobj.work.ChapterManuscript;

import java.util.*;

/**
 * 人物 beat 的字段级观察边界。引用定位不等于语义证明；本类绝不生成 CharacterEffect。
 * 非逐字概括可按 INTERPRETATION 留作明确条件观察，而不能升级成获知/完成事实。
 */
public final class CharacterBeatEvidencePolicy {
    public static final int SCHEMA_VERSION = 1;
    public static final String LOCATED = "BEAT_SOURCE_LOCATED_V1";
    private static final int MAX_QUOTE = 400;
    private static final int MAX_CONTEXT = 1200;
    private static final int MAX_VALUE = 400;
    private static final int MAX_REFS = 8;

    private CharacterBeatEvidencePolicy() { }

    public record FieldObservation(BeatField field, String value, String label, BeatFieldSupport support) { }

    private record BeatContext(CharacterStateProjector.Snapshot snapshot,
                               Map<String, CharacterEffect> confirmedEffects,
                               Set<String> knownNames) {
        private static final BeatContext EMPTY = new BeatContext(null, Map.of(), Set.of());
    }

    /** 只调用于新抽取，不回写旧书；先定位 quote，effect refs 留给 State.bind 后复核。 */
    public static void sanitizeNewObservations(ChapterSummaryEntity summary, ChapterManuscript manuscript) {
        process(summary, manuscript, List.of(), true);
    }

    /** 在 CharacterStateProjector.bind 之后调用；隔离字段永不自动重试/清空。 */
    public static void bind(ChapterSummaryEntity summary, ChapterManuscript manuscript,
                            List<ChapterSummaryEntity> history) {
        process(summary, manuscript, history, false);
    }

    private static void process(ChapterSummaryEntity summary, ChapterManuscript manuscript,
                                List<ChapterSummaryEntity> history, boolean preparing) {
        if (summary == null || summary.getCharacterBeats() == null) return;
        Objects.requireNonNull(manuscript, "manuscript");
        BeatContext context = preparing ? buildNamesOnlyContext(summary, history) : buildContext(summary, history);
        for (CharacterBeat beat : summary.getCharacterBeats()) {
            if (beat == null) continue;
            // bind 不重写旧观察。新生成缺支持必须由 sanitize 显式标成 v1，而非 legacy。
            if (!preparing && legacy(beat)) continue;
            beat.setSchemaVersion(SCHEMA_VERSION);
            beat.setChapterNo(manuscript.chapterNo());
            beat.setManuscriptHash(manuscript.hash());
            Map<BeatField, BeatFieldSupport> bound = new LinkedHashMap<>();
            Map<BeatField, PendingBeatField> pending = beat.getPendingFields() == null
                    ? new LinkedHashMap<>() : new LinkedHashMap<>(beat.getPendingFields());
            for (BeatField field : BeatField.values()) {
                String value = value(beat, field);
                if (blank(value)) continue;
                BeatFieldSupport input = beat.getSupport() == null ? null : beat.getSupport().get(field);
                String reason = shapeReason(input, value);
                BeatFieldSupport located = reason == null ? locate(input, manuscript.content()) : null;
                if (reason == null && located == null) reason = "QUOTE_OR_CONTEXT_NOT_CONTIGUOUS";
                if (reason == null && !preparing && !validRefs(located, context.confirmedEffects())) reason = "EFFECT_REF_NOT_CONFIRMED_OR_SOURCE_MISMATCH";
                if (reason == null && !literalOrConditional(field, value, located, context.confirmedEffects(), preparing)) reason = "CLAIM_NOT_LITERAL_USE_CONDITIONAL_INTERPRETATION";
                if (reason == null && explicitOtherSubject(beat, field, located, context.knownNames())) reason = "EXPLICIT_OTHER_SUBJECT";
                if (reason == null && !preparing && !ownRefs(beat, field, located, context)) reason = "EFFECT_REF_SUBJECT_MISMATCH";
                if (reason != null) {
                    // 原值和原支持留作诊断，重复绑定不覆盖既有 pending。
                    pending.putIfAbsent(field, new PendingBeatField(value, input, reason));
                    setValue(beat, field, null);
                } else {
                    bound.put(field, located);
                }
            }
            beat.setSupport(bound.isEmpty() ? null : bound);
            beat.setPendingFields(pending.isEmpty() ? null : pending);
        }
    }

    private static BeatContext buildNamesOnlyContext(ChapterSummaryEntity summary, List<ChapterSummaryEntity> history) {
        if (summary == null || summary.getChapterNo() == null) return BeatContext.EMPTY;
        Set<String> names = new LinkedHashSet<>();
        collectNames(summary, names);
        if (history != null) {
            for (ChapterSummaryEntity item : history) {
                if (item != null && item.getChapterNo() != null && item.getChapterNo() < summary.getChapterNo()) {
                    collectNames(item, names);
                }
            }
        }
        return new BeatContext(null, Map.of(), names);
    }

    /** 同章多个 beat / 字段共享单次状态重放与已知人名集，避免 O(N^3) 重复投影。 */
    private static BeatContext buildContext(ChapterSummaryEntity summary, List<ChapterSummaryEntity> history) {
        if (summary == null || summary.getChapterNo() == null) return BeatContext.EMPTY;
        int chapterNo = summary.getChapterNo();
        List<ChapterSummaryEntity> sources = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        if (history != null) {
            for (ChapterSummaryEntity item : history) {
                if (item != null && item.getChapterNo() != null && item.getChapterNo() < chapterNo) {
                    sources.add(item);
                    collectNames(item, names);
                }
            }
        }
        sources.add(summary);
        collectNames(summary, names);
        CharacterStateProjector.Replay replay = CharacterStateProjector.replay(sources, null);
        CharacterStateProjector.Snapshot snapshot = replay.snapshot();
        Map<String, CharacterEffect> effects = new LinkedHashMap<>();
        snapshot.facts().forEach((id, effect) -> {
            if (!snapshot.unresolvedIds().contains(id)) effects.put(effect.effectId(), effect);
        });
        // 同一事项旧的已确认事件仍可支持观察，不因后续状态替换而丢失历史来源。
        for (CharacterEffect effect : replay.events()) {
            if (!snapshot.unresolvedIds().contains(effect.factId()) && effect.kind() != CharacterEffect.Kind.ALIAS) {
                effects.put(effect.effectId(), effect);
            }
        }
        return new BeatContext(snapshot, effects, names);
    }

    private static String shapeReason(BeatFieldSupport support, String value) {
        if (value.length() > MAX_VALUE) return "OBSERVATION_TOO_LONG";
        if (support == null || support.attribution() == null) return "MISSING_FIELD_SUPPORT";
        boolean hasQuote = !blank(support.quote());
        boolean hasRefs = support.effectRefs() != null && !support.effectRefs().isEmpty();
        if (!hasQuote && !hasRefs) return "MISSING_QUOTE_OR_EFFECT_REF";
        if (hasQuote && support.quote().length() > MAX_QUOTE || support.context() != null && support.context().length() > MAX_CONTEXT)
            return "SUPPORT_TOO_LONG";
        if (!blank(support.context()) && (!hasQuote || !support.context().contains(support.quote()))) return "CONTEXT_MUST_CONTAIN_QUOTE";
        if (support.attribution() == BeatAttribution.INTERPRETATION && hasQuote && blank(support.context())) return "INTERPRETATION_NEEDS_CONTEXT";
        if (hasRefs && (support.effectRefs().size() > MAX_REFS || support.effectRefs().stream().anyMatch(ref -> ref == null
                || blank(ref.effectId()) || ref.chapterNo() == null || ref.chapterNo() <= 0 || !hash(ref.manuscriptHash()))))
            return "INVALID_EFFECT_REF";
        return null;
    }

    private static BeatFieldSupport locate(BeatFieldSupport support, String content) {
        Integer from = null;
        Integer to = null;
        String exactQuote = support.quote();
        String exactContext = support.context();
        if (!blank(support.quote())) {
            String anchor = blank(support.context()) ? support.quote() : support.context();
            int contextAt = uniqueIndex(content, anchor);
            int quoteAt = uniqueIndex(anchor, support.quote());
            if (contextAt < 0 || quoteAt < 0) return null;
            from = contextAt + quoteAt;
            to = from + support.quote().length();
            exactQuote = content.substring(from, to);
            if (!blank(support.context())) {
                exactContext = content.substring(contextAt, contextAt + anchor.length());
            }
        }
        // 忽略模型回填的偏移与 verification；根据实际输入重新定位。
        return new BeatFieldSupport(support.attribution(), exactQuote, exactContext,
                support.effectRefs(), from, to, LOCATED);
    }

    private static boolean literalOrConditional(BeatField field, String value, BeatFieldSupport support,
                                                Map<String, CharacterEffect> effects, boolean preparing) {
        if (conditional(support.attribution())) return true;
        if (support.attribution() == BeatAttribution.DIRECT_STATEMENT && ownField(field)
                && !blank(support.quote()) && quotedSpeech(support.quote())) return true;
        // 词面保留只是无损摘录，不宣称做过语义归因验证；发言内容仍不证明履行。
        if (!blank(support.quote()) && (field == BeatField.consequence || field == BeatField.relationshipChange
                ? trimTerminal(support.quote()).equals(trimTerminal(value)) : support.quote().contains(value))) return true;
        if (support.effectRefs() == null || support.effectRefs().isEmpty()) return false;
        // 摘要阶段 refs 尚未绑定；正式 bind 必须来自 confirmed 集且文本相同，不以动作 ref 推出送达。
        return preparing || support.effectRefs().stream().map(ref -> effects.get(ref.effectId()))
                .filter(Objects::nonNull).anyMatch(effect -> Objects.equals(value, effect.value()));
    }

    private static boolean ownField(BeatField field) {
        return field == BeatField.goal || field == BeatField.decision || field == BeatField.nextIntent;
    }

    private static boolean ownRefs(CharacterBeat beat, BeatField field, BeatFieldSupport support, BeatContext context) {
        if (!ownField(field) || support.effectRefs() == null || support.effectRefs().isEmpty()) return true;
        if (context.snapshot() == null) return false;
        String identity = context.snapshot().identity(beat.getName());
        Map<String, CharacterEffect> effects = context.confirmedEffects();
        for (BeatEffectRef ref : support.effectRefs()) {
            CharacterEffect effect = effects.get(ref.effectId());
            if (effect == null || !identity.equals(effect.characterId())) return false;
        }
        return true;
    }

    /** 仅挡已知其他人物的显式句首主体错配；不以缺姓名/心理谓词排除代词、动作或上下文。 */
    private static boolean explicitOtherSubject(CharacterBeat beat, BeatField field,
                                                BeatFieldSupport support, Set<String> knownNames) {
        if (!ownField(field) || blank(support.quote())) return false;
        String quote = support.quote().stripLeading();
        if (quote.startsWith(beat.getName())) return false;
        for (String name : knownNames) {
            if (!Objects.equals(name, beat.getName()) && quote.startsWith(name)) return true;
        }
        return false;
    }

    private static void collectNames(ChapterSummaryEntity summary, Set<String> names) {
        if (summary == null) return;
        if (summary.getCharacterBeats() != null) {
            for (CharacterBeat beat : summary.getCharacterBeats()) {
                if (beat != null && !blank(beat.getName())) names.add(beat.getName());
            }
        }
        if (summary.getCharacterStates() != null) {
            for (StateEntry state : summary.getCharacterStates()) {
                if (state != null && !blank(state.getName())) names.add(state.getName());
            }
        }
        if (summary.getCharacterEffects() != null) {
            for (CharacterEffect effect : summary.getCharacterEffects()) {
                if (effect != null && !blank(effect.character())) names.add(effect.character());
            }
        }
    }

    private static boolean validRefs(BeatFieldSupport support, Map<String, CharacterEffect> effects) {
        if (support.effectRefs() == null) return true;
        for (BeatEffectRef ref : support.effectRefs()) {
            CharacterEffect effect = effects.get(ref.effectId());
            if (effect == null || !Objects.equals(ref.chapterNo(), effect.chapterNo())
                    || !Objects.equals(ref.manuscriptHash(), effect.manuscriptHash())) {
                return false;
            }
        }
        return true;
    }

    /** 无正文的读盘投影仅检查绑定来源/形状/refs，绝不声称已复核正文语义。 */
    public static List<FieldObservation> observations(ChapterSummaryEntity summary, CharacterBeat beat,
                                                       List<ChapterSummaryEntity> history) {
        return observations(summary, beat, history, null);
    }

    private static List<FieldObservation> observations(ChapterSummaryEntity summary, CharacterBeat beat,
                                                       List<ChapterSummaryEntity> history, BeatContext shared) {
        if (beat == null || blank(beat.getName())) return List.of();
        List<FieldObservation> observations = new ArrayList<>();
        if (legacy(beat)) {
            for (BeatField field : BeatField.values()) {
                if (!blank(value(beat, field))) observations.add(new FieldObservation(field, value(beat, field),
                        "旧观察·未逐项复核，非确认事实", null));
            }
            return observations;
        }
        if (!Integer.valueOf(SCHEMA_VERSION).equals(beat.getSchemaVersion()) || summary == null
                || !Objects.equals(beat.getChapterNo(), summary.getChapterNo())
                || !hash(beat.getManuscriptHash()) || !Objects.equals(beat.getManuscriptHash(), summary.getManuscriptHash())) return List.of();
        BeatContext context = shared != null ? shared : buildContext(summary, history);
        Map<String, CharacterEffect> effects = context.confirmedEffects();
        for (BeatField field : BeatField.values()) {
            String value = value(beat, field);
            BeatFieldSupport support = beat.getSupport() == null ? null : beat.getSupport().get(field);
            if (blank(value) || shapeReason(support, value) != null || !LOCATED.equals(support.verification())
                    || !storedPosition(support) || !validRefs(support, effects)
                    || !literalOrConditional(field, value, support, effects, false)
                    || explicitOtherSubject(beat, field, support, context.knownNames())
                    || !ownRefs(beat, field, support, context)) continue;
            String label = switch (support.attribution()) {
                case OBSERVABLE -> "原文定位观察·非语义证明";
                case DIRECT_STATEMENT -> "直接发言内容·不证实兑现或真伪";
                case INTERPRETATION -> "可能（上下文解释，未证实）";
                case REPORTED -> "转述观察·未证实";
                case HYPOTHETICAL -> "假设观察·未发生";
                case AMBIGUOUS -> "归因不明观察·未证实";
            };
            observations.add(new FieldObservation(field, value, label, support));
        }
        return observations;
    }

    private static boolean storedPosition(BeatFieldSupport support) {
        if (blank(support.quote())) return support.quoteStart() == null && support.quoteEnd() == null;
        return support.quoteStart() != null && support.quoteStart() >= 0 && support.quoteEnd() != null
                && support.quoteEnd() - support.quoteStart() == support.quote().length();
    }

    /** 有正文时逐字段重查位置，模型/旧盘上的 verification 标记本身没有授权效力。 */
    public static List<FieldObservation> observations(ChapterSummaryEntity summary, CharacterBeat beat,
                                                       ChapterManuscript manuscript, List<ChapterSummaryEntity> history) {
        if (manuscript == null || summary == null || !Objects.equals(summary.getChapterNo(), manuscript.chapterNo())
                || !Objects.equals(summary.getManuscriptHash(), manuscript.hash())) return List.of();
        return observations(summary, beat, history).stream().filter(observation -> {
            if (observation.support() == null) return false;
            BeatFieldSupport located = locate(observation.support(), manuscript.content());
            return located != null && located.equals(observation.support());
        }).toList();
    }

    public static List<cn.novel.yonren.domain.novel.model.valobj.character.CharacterDepthReview.SourceRef> sourceRefs(
            ChapterSummaryEntity summary, FieldObservation observation, List<ChapterSummaryEntity> history) {
        var support = observation.support();
        if (support == null) return List.of();
        List<cn.novel.yonren.domain.novel.model.valobj.character.CharacterDepthReview.SourceRef> sources = new ArrayList<>();
        if (!blank(support.quote())) sources.add(new cn.novel.yonren.domain.novel.model.valobj.character.CharacterDepthReview.SourceRef(
                summary.getChapterNo(), summary.getManuscriptHash(), support.quote()));
        if (support.effectRefs() != null && !support.effectRefs().isEmpty()) {
            Map<String, CharacterEffect> effects = buildContext(summary, history).confirmedEffects();
            for (BeatEffectRef ref : support.effectRefs()) {
                var effect = effects.get(ref.effectId());
                if (effect != null && Objects.equals(ref.chapterNo(), effect.chapterNo())
                        && Objects.equals(ref.manuscriptHash(), effect.manuscriptHash())) {
                    sources.add(new cn.novel.yonren.domain.novel.model.valobj.character.CharacterDepthReview.SourceRef(
                            effect.chapterNo(), effect.manuscriptHash(), effect.evidence()));
                }
            }
        }
        return sources.stream().distinct().toList();
    }

    public static String renderFields(ChapterSummaryEntity summary, CharacterBeat beat, List<ChapterSummaryEntity> history) {
        return renderFields(summary, beat, history, null);
    }

    private static String renderFields(ChapterSummaryEntity summary, CharacterBeat beat,
                                       List<ChapterSummaryEntity> history, BeatContext shared) {
        List<FieldObservation> obs = observations(summary, beat, history, shared);
        if (obs.isEmpty()) return "";
        StringBuilder text = new StringBuilder();
        for (FieldObservation observation : obs) {
            text.append("｜").append(fieldLabel(observation.field())).append("[").append(observation.label()).append("]：")
                    .append(observation.value().replace('\n', '；').replace('\r', '；'));
            // 不丢掉原句中的限定/否定/发言归属；截取词面不能把整句的可能性抹成确定结果。
            if (observation.support() != null && !blank(observation.support().quote())) {
                String source = blank(observation.support().context()) ? observation.support().quote() : observation.support().context();
                text.append("（连续来源：").append(source.replace('\n', '；').replace('\r', '；')).append("）");
            }
        }
        return text.toString();
    }

    /**
     * 倒序渲染最近 limit 条非空人物行动轨迹（保持正序返回，避免全史重放后丢弃前段）。
     */
    static List<String> renderRecentBeatLines(List<ChapterSummaryEntity> summaries, int limit) {
        if (summaries == null || summaries.isEmpty() || limit <= 0) return List.of();
        List<String> reversed = new ArrayList<>(Math.min(limit, 16));
        for (int i = summaries.size() - 1; i >= 0 && reversed.size() < limit; i--) {
            ChapterSummaryEntity summary = summaries.get(i);
            if (summary == null || summary.getCharacterBeats() == null || summary.getCharacterBeats().isEmpty()) continue;
            BeatContext chapterCtx = null;
            List<CharacterBeat> beats = summary.getCharacterBeats();
            for (int j = beats.size() - 1; j >= 0 && reversed.size() < limit; j--) {
                CharacterBeat beat = beats.get(j);
                if (beat == null || blank(beat.getName())) continue;
                BeatContext ctxForBeat = null;
                if (!legacy(beat) && Integer.valueOf(SCHEMA_VERSION).equals(beat.getSchemaVersion())
                        && Objects.equals(beat.getChapterNo(), summary.getChapterNo())
                        && hash(beat.getManuscriptHash())
                        && Objects.equals(beat.getManuscriptHash(), summary.getManuscriptHash())) {
                    if (chapterCtx == null) chapterCtx = buildContext(summary, summaries);
                    ctxForBeat = chapterCtx;
                }
                String fields = renderFields(summary, beat, summaries, ctxForBeat);
                if (fields.isEmpty()) continue;
                reversed.add("- 第" + summary.getChapterNo() + "章 " + beat.getName() + fields);
            }
        }
        Collections.reverse(reversed);
        return reversed;
    }

    public static String fieldLabel(BeatField field) {
        return switch (field) {
            case goal -> "目标";
            case decision -> "决定/动作";
            case consequence -> "后果";
            case relationshipChange -> "关系变化";
            case nextIntent -> "后续意图";
        };
    }

    private static boolean legacy(CharacterBeat beat) {
        return beat.getSchemaVersion() == null && beat.getSupport() == null && beat.getPendingFields() == null
                && beat.getChapterNo() == null && beat.getManuscriptHash() == null;
    }

    private static boolean conditional(BeatAttribution attribution) {
        return attribution == BeatAttribution.INTERPRETATION || attribution == BeatAttribution.REPORTED
                || attribution == BeatAttribution.HYPOTHETICAL || attribution == BeatAttribution.AMBIGUOUS;
    }

    private static int uniqueIndex(String text, String part) {
        if (text == null || blank(part)) return -1;
        int exact = exactUniqueIndex(text, part);
        if (exact >= 0) return exact;
        if (text.contains(part)) return -1;
        // 仅在精确查找未命中时对中英文引号做 1:1 等长归一化，保持字符偏移严格对齐原文。
        return exactUniqueIndex(normalizeQuotes(text), normalizeQuotes(part));
    }

    private static int exactUniqueIndex(String text, String part) {
        int at = text.indexOf(part);
        return at >= 0 && text.indexOf(part, at + 1) < 0 ? at : -1;
    }

    private static String normalizeQuotes(String text) {
        return text.replace('“', '"').replace('”', '"')
                .replace('‘', '\'').replace('’', '\'');
    }

    /** 仅核对直接引语的呈现形状，不据引号判定发言可靠、承诺被接受或事情已发生。 */
    private static boolean quotedSpeech(String quote) {
        return paired(quote, '“', '”') || paired(quote, '「', '」') || paired(quote, '『', '』')
                || paired(quote, '"', '"') || paired(quote, '‘', '’');
    }

    private static boolean paired(String text, char opening, char closing) {
        int from = text.indexOf(opening);
        return from >= 0 && text.indexOf(closing, from + 1) > from + 1;
    }

    private static String trimTerminal(String value) {
        String text = value.strip();
        while (!text.isEmpty() && "。！？.!?".indexOf(text.charAt(text.length() - 1)) >= 0)
            text = text.substring(0, text.length() - 1).stripTrailing();
        return text;
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }

    private static boolean hash(String value) {
        if (value == null || value.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char c = value.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    private static String value(CharacterBeat beat, BeatField field) {
        return switch (field) {
            case goal -> beat.getGoal();
            case decision -> beat.getDecision();
            case consequence -> beat.getConsequence();
            case relationshipChange -> beat.getRelationshipChange();
            case nextIntent -> beat.getNextIntent();
        };
    }

    private static void setValue(CharacterBeat beat, BeatField field, String value) {
        switch (field) {
            case goal -> beat.setGoal(value);
            case decision -> beat.setDecision(value);
            case consequence -> beat.setConsequence(value);
            case relationshipChange -> beat.setRelationshipChange(value);
            case nextIntent -> beat.setNextIntent(value);
        }
    }
}
