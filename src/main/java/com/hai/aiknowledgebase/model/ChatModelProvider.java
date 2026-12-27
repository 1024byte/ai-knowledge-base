package com.hai.aiknowledgebase.model;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 对话 / 改写模型提供者（热切换入口）。
 *
 * <p>消费方每次调用时向本类取客户端，而不是注入具体 Bean，从而支持运行时切换。
 * 对话模型只认 {@code model_config} 中的生效配置，不再回落到 yml 的 bootstrap Bean：
 * 未配置或构建失败时直接抛出异常，避免评测 / 问答悄悄换成另一个模型。</p>
 */
@Slf4j
@Component
public class ChatModelProvider {

    private final ModelProfileResolver profileResolver;
    private final ModelClientFactory clientFactory;

    public ChatModelProvider(ModelProfileResolver profileResolver,
                             ModelClientFactory clientFactory) {
        this.profileResolver = profileResolver;
        this.clientFactory = clientFactory;
    }

    /** 当前生效的对话模型；未配置或构建失败直接报错，不回落到 yml。 */
    public ChatModel chat() {
        ModelProfile profile = safeResolve(ModelBizType.CHAT);
        if (profile == null) {
            throw new IllegalStateException(
                    "未配置生效的对话模型：请在「模型管理」中启用一条 CHAT 类型的模型（model_config.biz_type=CHAT, is_active=true）");
        }
        try {
            return clientFactory.chat(profile);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "构建对话模型失败（" + profileProvider(profile) + "）: " + e.getMessage(), e);
        }
    }

    /** 当前生效的流式对话模型；未配置或构建失败直接报错，不回落到 yml。 */
    public StreamingChatModel streaming() {
        ModelProfile profile = safeResolve(ModelBizType.CHAT);
        if (profile == null) {
            throw new IllegalStateException(
                    "未配置生效的对话模型：请在「模型管理」中启用一条 CHAT 类型的模型（model_config.biz_type=CHAT, is_active=true）");
        }
        try {
            return clientFactory.streaming(profile);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "构建流式对话模型失败（" + profileProvider(profile) + "）: " + e.getMessage(), e);
        }
    }

    /** 报错文案里带上供应商与模型名，便于定位是哪条配置有问题。 */
    private String profileProvider(ModelProfile profile) {
        try {
            return profile.getProvider() + "/" + profile.getModelName();
        } catch (Exception e) {
            return "profile#" + profile.getId();
        }
    }

    /** 当前生效的查询改写模型；未配置或构建失败直接报错。 */
    public ChatModel rewrite() {
        ModelProfile profile = safeResolve(ModelBizType.REWRITE);
        if (profile == null) {
            throw new IllegalStateException(
                    "未配置生效的查询改写模型：请在「模型管理」中启用一条 REWRITE 类型的模型（model_config.biz_type=REWRITE, is_active=true）");
        }
        try {
            return clientFactory.chat(profile);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "构建查询改写模型失败（" + profileProvider(profile) + "）: " + e.getMessage(), e);
        }
    }

    /**
     * 是否配置了生效的查询改写模型。
     *
     * <p>仅判断配置是否存在，不代表模型服务可达；实际调用失败由调用方降级处理。</p>
     */
    public boolean isRewriteConfigured() {
        return safeResolve(ModelBizType.REWRITE) != null;
    }

    /**
     * 当前生效的评测标注模型（标准答案草稿）。
     *
     * <p>未配置 EVAL 时回退对话模型，保证升级后行为不变；两者都没有时由
     * {@link #chat()} 抛出带配置指引的异常。</p>
     */
    public ChatModel evalModel() {
        ModelProfile profile = evalProfile();
        if (profile == null) {
            return chat();
        }
        try {
            return clientFactory.chat(profile);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "构建评测标注模型失败（" + profileProvider(profile) + "）: " + e.getMessage(), e);
        }
    }

    /**
     * 评测标注模型配置快照：未配置 EVAL 时回退 CHAT。
     *
     * <p>供 token 计量读取供应商与模型名，避免回退场景被标成 BOOTSTRAP。</p>
     */
    public ModelProfile evalProfile() {
        ModelProfile profile = safeResolve(ModelBizType.EVAL);
        return profile != null ? profile : safeResolve(ModelBizType.CHAT);
    }

    /**
     * 当前生效的指定业务模型配置快照。
     *
     * <p>返回 {@code null} 表示回落 yml bootstrap 配置。供 token 计量等旁路逻辑读取
     * 供应商与模型名，不参与客户端构建。</p>
     */
    public ModelProfile currentProfile(ModelBizType type) {
        return safeResolve(type);
    }

    private ModelProfile safeResolve(ModelBizType type) {
        try {
            return profileResolver.resolve(type);
        } catch (Exception e) {
            log.warn("解析模型配置失败，回落 yml 配置: type={}, err={}", type, e.getMessage());
            return null;
        }
    }
}
