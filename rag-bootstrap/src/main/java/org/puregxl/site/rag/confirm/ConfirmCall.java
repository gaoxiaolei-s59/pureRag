package org.puregxl.site.rag.confirm;

/** 工具名和展示名对应本次选中的工具，arguments 保存用户看到并确认的原始 JSON 参数。 */
public record ConfirmCall(String name, String displayName, String arguments) {
}
