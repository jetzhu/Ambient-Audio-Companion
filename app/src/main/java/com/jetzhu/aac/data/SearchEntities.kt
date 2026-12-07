package com.jetzhu.aac.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.FtsOptions
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 检索索引的"文档表":一行 = 一条可被搜到的记录(转写段 / 笔记 / 页面)。
 *
 * 索引是**派生数据**:随时可由源表重建([com.jetzhu.aac.records.SearchIndexer.rebuild]),
 * 不同步、不备份。这里只存定位信息;原文回源表取,分词后的文本在 [SearchFtsEntity]。
 */
@Entity(
    tableName = "search_docs",
    indices = [
        Index(value = ["kind", "refId"], unique = true),
        Index("timeMs"),
    ]
)
data class SearchDocEntity(
    /** 同时是 [SearchFtsEntity] 的 rowid */
    @PrimaryKey(autoGenerate = true)
    val docId: Long = 0,

    /** 记录类型,见 [com.jetzhu.aac.records.RecordKind] */
    val kind: String,

    /** 源记录 id(转写段是自增 id 的字符串形式;笔记/页面是 UUID) */
    val refId: String,

    /** 记录在时间轴上的位置(绝对 epoch ms),供按时间过滤 / 排序 */
    val timeMs: Long,
)

/**
 * FTS4 全文索引。rowid = [SearchDocEntity.docId]。
 *
 * [body] 存的**不是原文**,而是 [com.jetzhu.aac.records.SearchText.toIndexText] 处理后的 token 串
 * (中日韩逐字切、其余按词小写)。SQLite 自带分词器不会切中文,所以在入库前自己切。
 * porter 分词器:英文词干化(meeting/meetings 互通),非 ASCII token 原样通过。
 */
@Fts4(tokenizer = FtsOptions.TOKENIZER_PORTER)
@Entity(tableName = "search_fts")
data class SearchFtsEntity(
    @PrimaryKey
    @ColumnInfo(name = "rowid")
    val rowid: Long,

    val body: String,
)

/**
 * 存储层自己的少量状态(键值)。目前只有检索索引的进度游标。
 * 和索引放同一个库:库没了游标也跟着没,不会出现"游标说索引过了、其实索引是空的"。
 */
@Entity(tableName = "store_meta")
data class StoreMetaEntity(
    @PrimaryKey
    val name: String,

    val value: String,
)
