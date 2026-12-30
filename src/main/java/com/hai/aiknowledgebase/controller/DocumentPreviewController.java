package com.hai.aiknowledgebase.controller;

import com.hai.aiknowledgebase.dto.KnowledgeDocumentContentVO;
import com.hai.aiknowledgebase.service.KnowledgeDocumentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * <h2>文档原文预览接口</h2>
 *
 * <p>供智能问答「参考来源 → 查看原文」在新标签页直接打开解析后的 Markdown 文本。
 * 返回纯文本而非 JSON，浏览器可直接渲染；该路径在
 * {@code SecurityConfig} 中已放行。</p>
 *
 * <h3>接口列表</h3>
 * <table>
 *   <tr><th>方法</th><th>路径</th><th>说明</th></tr>
 *   <tr><td>GET</td><td>/api/documents/{id}/content</td><td>以纯文本返回文档解析内容</td></tr>
 * </table>
 */
@Slf4j
@RestController
@RequestMapping("/api/documents")
@RequiredArgsConstructor
public class DocumentPreviewController {

    private final KnowledgeDocumentService knowledgeDocumentService;

    /**
     * <h3>预览文档解析内容</h3>
     *
     * <p>与 {@code GET /api/knowledge-documents/{id}/content} 读取同一份解析文件，
     * 但直接返回 Markdown 原文，便于浏览器新标签页打开。</p>
     *
     * @param id 文档 ID
     * @return 解析后的 Markdown 纯文本；文档未解析时由全局异常处理返回错误信息
     */
    @GetMapping(value = "/{id}/content", produces = "text/plain;charset=UTF-8")
    public ResponseEntity<String> preview(@PathVariable Long id) {
        log.info("收到文档原文预览请求: id={}", id);
        KnowledgeDocumentContentVO vo = knowledgeDocumentService.getParsedContent(id);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/plain;charset=UTF-8"))
                .body(vo.getContent());
    }
}
