package cn.novel.yonren.domain.novel.model.valobj.work;

import org.apache.commons.lang3.StringUtils;

/**
 * 书籍级生成策略：新书创建时确定并固化在 story-meta.json，续写、重试与编辑均沿用原书模式。
 * LEGACY 保持原有卷/阶段蓝图链路；MINI_ARC 使用“排戏构想 → 按需选材 → 整幕连写 → 读实稿分章交付”。
 */
public enum PlanningMode {
    LEGACY,
    MINI_ARC;

    public static PlanningMode normalize(String raw) {
        if (StringUtils.isBlank(raw)) {
            return LEGACY;
        }
        try {
            return PlanningMode.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            return LEGACY;
        }
    }

    public static boolean isMiniArc(String raw) {
        return normalize(raw) == MINI_ARC;
    }
}
