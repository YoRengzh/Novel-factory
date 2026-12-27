package cn.novel.yonren.domain.novel.service.armory.quality;

import cn.novel.yonren.types.enums.ResponseCode;
import cn.novel.yonren.types.exception.AppException;

import java.util.regex.Pattern;

/** 只检查自动生成稿的整篇外形。短章、角色对白与正文中出现的拒绝措辞本身不构成错误。 */
public final class GeneratedProseGuard {
    private GeneratedProseGuard() { }

    private static final Pattern REFUSAL = Pattern.compile(
            "(?iu)^(?:(?:很|非常|十分)?(?:抱歉|对不起|遗憾)[，,。!！\\s]*)?"
                    + "(?:作为(?:一个|一名)?(?:AI|人工智能|语言模型)[^，,。\\n]{0,20}[，,\\s]*)?"
                    + "(?:我|本模型)?(?:无法|不能|不便|没法|不可以)(?:为(?:你|您)|帮(?:你|您)|按照?要求)?"
                    + "(?:继续创作|继续写作|继续生成|续写|生成|撰写|提供|创作|完成|回应|协助|帮助|满足|处理|执行|写出)"
                    + "(?:[。！？!.,，\\s]|(?:这个|该|此|您|你|这|相关|包含|涉及|这样|上述|任何|所|小说|正文|故事|内容|请求|章节)).*"
                    + "|^(?:(?:i(?:'m|’m| am) )?sorry[,.! ]+)?i (?:can(?:not|'t|’t)|am unable to) "
                    + "(?:continue|write|provide|generate|help|assist|comply|fulfill|create)\\b.*",
            Pattern.DOTALL);
    private static final Pattern PLACEHOLDER = Pattern.compile(
            "(?iu)^[\\s#*【\\[（(《<]*+(?:正文|章节正文|以下是(?:您要求的)?(?:小说)?正文|待补充|待续写|待生成|此处填写正文|"
                    + "此处省略|正文内容|暂无内容|暂无正文|TODO|placeholder|insert (?:text|content) here)"
                    + "[\\s…。.：:】\\]）)》>*]*+$");

    public static void requireProse(String body, int chapterNo) {
        String text = body == null ? "" : body.strip();
        if (text.isBlank() || text.equals("[]") || text.equals("{}") || PLACEHOLDER.matcher(text).matches()) {
            throw new Rejected(chapterNo, "空稿或占位文本", text);
        }
        if (REFUSAL.matcher(text).matches() && !text.matches("(?s).*\\R\\s*[“「『\"].*")) {
            throw new Rejected(chapterNo, "模型拒答", text);
        }
    }

    public static final class Rejected extends AppException {
        private final String draft;
        private Rejected(int chapterNo, String reason, String draft) {
            super(ResponseCode.UN_ERROR.getCode(), "第 " + chapterNo + " 章检测到" + reason + "，已停止生成，未提交该稿。");
            this.draft = draft;
        }

        public String draft() {
            return draft;
        }
    }
}
