package com.hai.aiknowledgebase.controller;

import com.hai.aiknowledgebase.common.Result;
import com.hai.aiknowledgebase.dto.PromptItemVO;
import com.hai.aiknowledgebase.dto.PromptSaveRequest;
import com.hai.aiknowledgebase.dto.PromptVersionVO;
import com.hai.aiknowledgebase.entity.PromptHistory;
import com.hai.aiknowledgebase.service.PromptService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * <h2>Prompt 模板管理接口</h2>
 *
 * <h3>接口列表</h3>
 * <table>
 *   <tr><th>方法</th><th>路径</th><th>说明</th></tr>
 *   <tr><td>GET</td><td>/api/prompts</td><td>模板总览列表（聚合 APPLIED/DRAFT 状态）</td></tr>
 *   <tr><td>GET</td><td>/api/prompts/versions?key=</td><td>某模板的版本历史</td></tr>
 *   <tr><td>POST</td><td>/api/prompts/save</td><td>保存新版本（登录即可，自动 v+1）</td></tr>
 *   <tr><td>POST</td><td>/api/prompts/apply</td><td>最新 DRAFT → APPLIED（需管理员）</td></tr>
 *   <tr><td>POST</td><td>/api/prompts/rollback</td><td>回退到默认版本（需管理员）</td></tr>
 *   <tr><td>GET</td><td>/api/prompts/history?key=</td><td>操作审计日志</td></tr>
 * </table>
 */
@Slf4j
@RestController
@RequestMapping("/api/prompts")
@RequiredArgsConstructor
public class PromptController {

    private final PromptService promptService;

    /**
     * <h3>Prompt 模板总览</h3>
     *
     * @return 全部模板（按 sort_order），每个模板合并 APPLIED 版本号/预览/DRAFT 状态
     */
    @GetMapping
    public Result<List<PromptItemVO>> list() {
        log.info("查询 Prompt 模板总览");
        return Result.success(promptService.list());
    }

    /**
     * <h3>查询版本历史</h3>
     *
     * @param key Prompt 唯一键，如 "rag.system"
     */
    @GetMapping("/versions")
    public Result<List<PromptVersionVO>> versions(@RequestParam String key) {
        log.info("查询 Prompt 版本历史: {}", key);
        return Result.success(promptService.listVersions(key));
    }

    /**
     * <h3>保存新版本</h3>
     *
     * <h4>请求示例</h4>
     * <pre>{@code
     * POST /api/prompts/save
     * {
     *   "templateKey": "rag.system",
     *   "content": "...完整 prompt 内容...",
     *   "changeSummary": "调整引用编号规则"
     * }
     * }</pre>
     */
    @PostMapping("/save")
    public Result<PromptVersionVO> save(@Valid @RequestBody PromptSaveRequest request) {
        log.info("保存 Prompt 新版本: {}, content={}字符", request.getTemplateKey(),
                request.getContent() == null ? 0 : request.getContent().length());
        return Result.success(promptService.save(
                request.getTemplateKey(),
                request.getContent(),
                request.getChangeSummary()));
    }

    /**
     * <h3>应用最新 DRAFT 版本</h3>
     *
     * <h4>请求示例</h4>
     * <pre>{@code
     * POST /api/prompts/apply
     * { "templateKey": "rag.system" }
     * }</pre>
     */
    @PostMapping("/apply")
    public Result<Void> apply(@Valid @RequestBody PromptSingleKeyRequest request) {
        log.info("应用 Prompt: {}", request.getTemplateKey());
        promptService.apply(request.getTemplateKey());
        return Result.success();
    }

    /**
     * <h3>回退到默认版本</h3>
     *
     * <h4>请求示例</h4>
     * <pre>{@code
     * POST /api/prompts/rollback
     * { "templateKey": "rag.system" }
     * }</pre>
     */
    @PostMapping("/rollback")
    public Result<Void> rollback(@Valid @RequestBody PromptSingleKeyRequest request) {
        log.info("回退 Prompt: {}", request.getTemplateKey());
        promptService.rollback(request.getTemplateKey());
        return Result.success();
    }

    /**
     * <h3>查询操作历史</h3>
     *
     * @param key 可空；空则返回全部模板历史
     */
    @GetMapping("/history")
    public Result<List<PromptHistory>> history(@RequestParam(required = false) String key) {
        log.info("查询 Prompt 历史: {}", key);
        return Result.success(promptService.history(key));
    }

    /**
     * 内部请求体：仅一个 templateKey 字段。
     * 单独提类保持接口风格与 ParamController 对齐（ParamSaveRequest / ParamApplyRequest）。
     */
    public static class PromptSingleKeyRequest {
        private String templateKey;
        public String getTemplateKey() { return templateKey; }
        public void setTemplateKey(String v) { this.templateKey = v; }
    }
}
