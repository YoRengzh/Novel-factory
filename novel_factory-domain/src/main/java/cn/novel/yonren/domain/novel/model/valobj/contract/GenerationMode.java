package cn.novel.yonren.domain.novel.model.valobj.contract;


public enum GenerationMode {

    /** 契约完整：表达自由。 */
    FREE("自由写作"),

    /** 任务或事件缺失，仅供体检记录。 */
    RECOVERY("计划信息不全");

    private final String label;

    GenerationMode(String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }

    public static GenerationMode decide(ChapterContract contract) {
        return contract != null && contract.isComplete() ? FREE : RECOVERY;
    }
}
