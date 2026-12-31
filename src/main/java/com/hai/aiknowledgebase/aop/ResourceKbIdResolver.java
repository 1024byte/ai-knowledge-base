package com.hai.aiknowledgebase.aop;

import com.hai.aiknowledgebase.annotation.KbResource;
import com.hai.aiknowledgebase.annotation.RequireKbRole;
import com.hai.aiknowledgebase.entity.EvalDataset;
import com.hai.aiknowledgebase.entity.EvalRun;
import com.hai.aiknowledgebase.entity.KnowledgeDocument;
import com.hai.aiknowledgebase.entity.KnowledgeDocumentChunk;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.EvalDatasetMapper;
import com.hai.aiknowledgebase.mapper.EvalRunMapper;
import com.hai.aiknowledgebase.mapper.KnowledgeDocumentChunkMapper;
import com.hai.aiknowledgebase.mapper.KnowledgeDocumentMapper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.beans.BeanWrapperImpl;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

import java.lang.reflect.RecordComponent;
import java.util.Map;

/**
 * <h2>知识库 ID 解析器实现</h2>
 *
 * <p>优先从方法参数取 ID（@PathVariable / @RequestParam / 请求体字段），
 * 再按资源类型反查所属知识库：</p>
 * <ul>
 *   <li>DOCUMENT → {@code knowledge_document.kb_id}</li>
 *   <li>CHUNK → 切片所属文档 → {@code kb_id}</li>
 *   <li>DATASET → {@code eval_dataset.kb_id}</li>
 *   <li>RUN → {@code eval_run.kb_id}</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ResourceKbIdResolver implements KbIdResolver {

    private final KnowledgeDocumentMapper knowledgeDocumentMapper;
    private final KnowledgeDocumentChunkMapper knowledgeDocumentChunkMapper;
    private final EvalDatasetMapper evalDatasetMapper;
    private final EvalRunMapper evalRunMapper;

    @Override
    public boolean supports(KbResource resource) {
        return resource != null;
    }

    @Override
    public Long resolve(ProceedingJoinPoint joinPoint, RequireKbRole annotation) {
        KbResource resource = annotation.resource();
        String idParam = annotation.idParam().isBlank()
                ? resource.getDefaultIdParam()
                : annotation.idParam();

        Long id = extractId(joinPoint, idParam);
        if (id == null) {
            if (resource == KbResource.KB) {
                // 全局作用域（如参数管理的全局配置）由目标方法自行裁决
                log.debug("未解析到知识库 ID，交由目标方法处理: {}", idParam);
                return null;
            }
            throw new BusinessException(400, "缺少资源 ID 参数: " + idParam);
        }

        return switch (resource) {
            case KB -> id;
            case DOCUMENT -> documentKbId(id);
            case CHUNK -> chunkKbId(id);
            case DATASET -> datasetKbId(id);
            case RUN -> runKbId(id);
        };
    }

    private Long documentKbId(Long documentId) {
        KnowledgeDocument doc = knowledgeDocumentMapper.selectById(documentId);
        if (doc == null) {
            throw new BusinessException(404, "文档不存在");
        }
        return doc.getKbId();
    }

    private Long chunkKbId(Long chunkId) {
        KnowledgeDocumentChunk chunk = knowledgeDocumentChunkMapper.selectById(chunkId);
        if (chunk == null) {
            throw new BusinessException(404, "切片不存在");
        }
        return documentKbId(chunk.getDocumentId());
    }

    private Long datasetKbId(Long datasetId) {
        EvalDataset dataset = evalDatasetMapper.selectById(datasetId);
        if (dataset == null) {
            throw new BusinessException(404, "评测集不存在");
        }
        return dataset.getKbId();
    }

    private Long runKbId(Long runId) {
        EvalRun run = evalRunMapper.selectById(runId);
        if (run == null) {
            throw new BusinessException(404, "评测运行不存在");
        }
        return run.getKbId();
    }

    /**
     * 从方法参数或请求作用域中提取 Long 型 ID。
     *
     * <p>依次尝试：同名简单参数 → 请求体对象同名字段（record 组件 / JavaBean 属性）
     * → 请求路径变量与查询参数（兜底，避免编译未保留参数名时取不到）。</p>
     */
    private Long extractId(ProceedingJoinPoint joinPoint, String name) {
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        String[] paramNames = signature.getParameterNames();
        Object[] args = joinPoint.getArgs();

        if (paramNames != null) {
            for (int i = 0; i < paramNames.length; i++) {
                if (!name.equals(paramNames[i]) || args[i] == null) {
                    continue;
                }
                if (args[i] instanceof Number number) {
                    return number.longValue();
                }
            }
            for (Object arg : args) {
                if (arg == null || isSimpleValue(arg)) {
                    continue;
                }
                Long nested = readNestedId(arg, name);
                if (nested != null) {
                    return nested;
                }
            }
        }

        return readFromRequest(name);
    }

    private boolean isSimpleValue(Object arg) {
        return arg instanceof CharSequence || arg instanceof Number || arg instanceof Boolean;
    }

    private Long readNestedId(Object arg, String name) {
        Class<?> type = arg.getClass();
        if (type.isRecord()) {
            for (RecordComponent component : type.getRecordComponents()) {
                if (!component.getName().equals(name)) {
                    continue;
                }
                try {
                    Object value = component.getAccessor().invoke(arg);
                    return value instanceof Number number ? number.longValue() : null;
                } catch (ReflectiveOperationException e) {
                    return null;
                }
            }
        }
        try {
            BeanWrapperImpl wrapper = new BeanWrapperImpl(arg);
            if (wrapper.isReadableProperty(name)) {
                Object value = wrapper.getPropertyValue(name);
                return value instanceof Number number ? number.longValue() : null;
            }
        } catch (Exception e) {
            log.debug("读取请求体字段失败: field={}, type={}", name, type.getSimpleName());
        }
        return null;
    }

    private Long readFromRequest(String name) {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (!(attributes instanceof ServletRequestAttributes servletAttributes)) {
            return null;
        }
        HttpServletRequest request = servletAttributes.getRequest();

        Object uriVariables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (uriVariables instanceof Map<?, ?> variables) {
            Long parsed = parseLong(variables.get(name));
            if (parsed != null) {
                return parsed;
            }
        }
        return parseLong(request.getParameter(name));
    }

    private Long parseLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.valueOf(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
