package cn.novel.yonren.domain.novel.service.armory.writer;

/**
 * 人物决策卡与后果观察的正文视图。设计卡帮助人物作出符合自身价值的选择，但不授权新事实。
 */
public final class WriterCharacterContext {

    private WriterCharacterContext() {
    }

    /** 后果观察只保留人物选择及其结果，去掉内层重复【】标题和章节号，直接并入开场状态。 */
    public static String renderFeedback(String observation) {
        if (observation == null || observation.isBlank()) {
            return "";
        }
        String cleaned = observation.strip()
                .replaceAll("【人物后果观察[^】]*】\\s*", "")
                .replaceAll("第\\d+章人物选择观察：", "")
                .strip();
        if (cleaned.isEmpty()) {
            return "";
        }
        return "- 此前选择参考：" + cleaned + "\n";
    }
}
