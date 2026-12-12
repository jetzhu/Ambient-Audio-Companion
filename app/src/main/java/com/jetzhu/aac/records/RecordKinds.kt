package com.jetzhu.aac.records

/**
 * 记录模型里的几组"开放集合"取值(见 protocol/records.md)。
 *
 * 都存成字符串而不是枚举序号:手机与 PC 共用同一份取值,以后加新值不需要迁移数据库。
 * 读到不认识的值要原样保留,不要丢。
 */

/** 四层记录的类型,用作链接端点和检索文档的 kind。 */
object RecordKind {
    /** a 层:原始采集(目前只有音频,存 recordings 表) */
    const val CAPTURE = "capture"

    /** b 层:转写段 */
    const val SEGMENT = "segment"

    /** c 层:笔记 */
    const val NOTE = "note"

    /** d 层:页面 */
    const val PAGE = "page"

    /** AAC 在对话里说的话(assistant_turns;不属于 a–d 哪一层,挨着 b 层)。只作检索文档的 kind,不是链接端点 */
    const val ASSISTANT = "assistant"

    /**
     * 笔记里的一条条目(人物 / 决定 / 待办 / 事实)。只作检索文档的 kind,不是链接端点:
     * 条目单独进索引,时间是它出自的那句话的时间,所以问"什么时候说的"能直接落到那一刻。
     * 检索文档的 refId 是 "笔记id/条目id"([itemRef])。
     */
    const val ITEM = "item"

    /** 默认检索的类型(条目和它所在的笔记说的是一回事,一般的检索不单列条目) */
    val SEARCHABLE: List<String> = listOf(SEGMENT, NOTE, PAGE)

    /** 回答问题时检索的类型:多了条目,问"什么时候说的"能直接落到那一刻 */
    val FOR_ANSWERS: List<String> = listOf(SEGMENT, NOTE, PAGE, ITEM, ASSISTANT)

    /** 条目在检索索引里的 refId */
    fun itemRef(noteId: String, itemId: String): String = "$noteId/$itemId"
}

/** 笔记条目类型([com.jetzhu.aac.data.NoteItemEntity.kind])。 */
object NoteItemKind {
    const val PERSON = "person"
    const val DECISION = "decision"
    const val ACTION = "action"
    const val FACT = "fact"
}

/** 页面类型([com.jetzhu.aac.data.PageEntity.kind])。 */
object PageKind {
    /** 每日摘要;pageKey = 本地日期 "yyyy-MM-dd" */
    const val DAY = "day"
    const val PERSON = "person"
    const val PROJECT = "project"
}

/** 链接关系([com.jetzhu.aac.data.RecordLinkEntity.relation])。 */
object LinkRelation {
    /** 页面汇总了这条记录(每日摘要 → 当天的笔记) */
    const val CONTAINS = "contains"

    /** 记录里提到了这个人 / 项目(笔记 → 人物页) */
    const val MENTIONS = "mentions"

    /** 一般性的相关(页面 ↔ 页面) */
    const val RELATED = "related"
}

/** 链接端点:某一层的某条记录。 */
data class RecordRef(val kind: String, val id: String)
