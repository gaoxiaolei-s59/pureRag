package org.puregxl.site.knowledge.event;

/** 文档或分块的可检索内容发生变化，订阅者在提交后按文档 ID 从数据库读取最新版本。 */
public record KnowledgeDocumentChanged(String docId) {
}
