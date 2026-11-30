package com.concordia.cloudcowork.core.document.model.enums;

/** 对应 core.document_node.type，按枚举名称存储，不使用 ordinal。 */
public enum DocumentNodeType {
    /** 文件夹：允许包含子节点，不保存文档正文。 */
    FOLDER,
    /** 协作文档的目录条目：正文由后续协作模块保存，不允许包含子节点。 */
    DOCUMENT,
    /** 普通上传文件：字节保存在私有对象存储，不能参与 Yjs 协作或包含子节点。 */
    FILE
}
