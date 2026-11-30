package cn.novel.yonren.domain.novel.service.armory.audit;

/**
 * 审校 prompt 变体开关：
 * B = 编号判据目录 + 三态锚样例（默认）；A = 经典简洁判据（通过 -Daudit.prompt.variant=A 回退）。
 */
public final class AuditPromptVariant {

    public static final String SYSTEM_PROPERTY = "audit.prompt.variant";

    private AuditPromptVariant() {
    }

    public static String active() {
        return System.getProperty(SYSTEM_PROPERTY, "B");
    }

    public static boolean isB() {
        return "B".equalsIgnoreCase(active());
    }
}
