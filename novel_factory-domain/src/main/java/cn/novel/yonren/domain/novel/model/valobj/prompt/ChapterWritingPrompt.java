package cn.novel.yonren.domain.novel.model.valobj.prompt;

/** 正文任务与材料可供修订复用，交付格式和单次生成说明仅发送给写手。 */
public record ChapterWritingPrompt(String taskAndContext, String outputFormat, String generationGuidance) {

    public ChapterWritingPrompt(String taskAndContext, String outputFormat) {
        this(taskAndContext, outputFormat, "");
    }

    public ChapterWritingPrompt withGenerationGuidance(String guidance) {
        return new ChapterWritingPrompt(taskAndContext, outputFormat, guidance);
    }

    public String render() {
        return taskAndContext + outputFormat + generationGuidance;
    }
}
