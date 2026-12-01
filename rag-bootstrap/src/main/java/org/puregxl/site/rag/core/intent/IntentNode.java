package org.puregxl.site.rag.core.intent;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;
import org.puregxl.site.rag.enums.IntentKind;
import org.puregxl.site.rag.enums.IntentLevel;

import java.util.ArrayList;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IntentNode {
    /**
     * 数据库主键。
     * CRUD 场景需要使用该字段作为更新/删除定位键，避免和业务 intentCode 混用。
     */
    private String recordId;

    /**
     * 唯一标识，如：
     * - "group" / "group-hr" / "biz-oa-intro" / "middleware-redis"
     */
    private String id;

    /**
     * 知识库 ID
     */
    private String kbId;

    /**
     * 展示名称，如「人事」「OA系统」「数据安全」
     */
    private String name;

    /**
     * 语义说明，用于向量化时的语义提示词
     */
    private String description;

    /**
     * 所属层级：DOMAIN / CATEGORY / TOPIC
     */
    private IntentLevel level;

    /**
     * 父节点 ID，根节点为 null
     */
    private String parentId;

    /**
     * 示例问题：尤其是“叶子节点”，可以放典型问法，帮助向量模型更精准对齐
     */
    @Builder.Default
    private List<String> examples = new ArrayList<>();


    @Builder.Default
    private List<String> children = new ArrayList<>();


    /**
     * 仅用于排查/打印的全路径，如「集团信息化 > 人事」
     */
    @Builder.Default
    private String fullPath = "";

    /**
     * 这类节点属于知识库还是系统交互
     */
    @Builder.Default
    private IntentKind kind = IntentKind.KB;

    /**
     * Milvus Collection 名称（仅对 kind=KB 有意义）
     */
    private String collectionName;

    /**
     * MCP 工具 ID（仅对 kind=MCP 有意义）
     */
    private String mcpToolId;

    /** MCP 工具执行前是否强制确认，1 开启，0 使用服务端的只读声明。 */
    private Integer requireConfirm;

    /**
     * 节点级检索 TopK（可选）
     * 未配置时回退到全局 TopK
     */
    private Integer topK;

    /**
     * 短规则片段（可选）
     */
    private String promptSnippet;

    /**
     * 场景用的完整 Prompt 模板（可选）
     */
    private String promptTemplate;

    /**
     * 参数提取提示词模板（MCP 模式专属）
     * 如果配置了此字段，MCP 参数提取时使用自定义提示词
     */
    private String paramPromptTemplate;

    /**
     * 是否为“最终节点”（叶子节点）：
     * - 叶子节点才挂知识库（Milvus Collection）
     * - 叶子节点才会参与意图匹配打分
     */
    @JsonIgnore
    public boolean isLeaf() {
        return children == null || children.isEmpty();
    }

    /**
     * 是否为 KB 类型节点
     */
    @JsonIgnore
    public boolean isKB() {
        return kind == null || kind == IntentKind.KB;
    }

    /**
     * 是否为 MCP 类型节点
     */
    @JsonIgnore
    public boolean isMCP() {
        return kind == IntentKind.MCP;
    }

    /**
     * 是否为 SYSTEM 类型节点
     */
    @JsonIgnore
    public boolean isSystem() {
        return kind == IntentKind.SYSTEM;
    }
}
