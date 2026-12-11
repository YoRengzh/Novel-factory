package cn.novel.yonren.domain.novel.adapter.llm;

import cn.novel.yonren.domain.novel.model.valobj.LlmCall;
import cn.novel.yonren.domain.novel.model.valobj.StoryVO;
import cn.novel.yonren.types.enums.ModelScene;

/**
 * LLM 网关端口：领域层唯一的模型访问出口，屏蔽具体供应商与客户端细节。
 * 实现位于 infrastructure（Spring AI 适配）
 */
public interface LlmGateway {

    /**
     * 判断是否有可用的独立场景路由（本地配置检查，不探测供应商）。
     * 未实现独立路由的网关默认拒绝；支持时 complete 仍须自行校验并禁止通用模型降级。
     */
    default boolean supportsDedicatedScene(StoryVO.Module module, ModelScene scene) {
        return false;
    }

    /**
     * 执行一次补全并返回文本
     *
     * @param module 请求级供应商/模型配置（baseUrl/apiKey/model/maxTokens）
     * @param call   调用描述（消息与参数覆盖项）
     */
    String complete(StoryVO.Module module, LlmCall call);

}
