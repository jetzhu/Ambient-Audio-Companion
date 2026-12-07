# AAC 记录模型 v1(手机与 PC 共用)

> 单一真相源(REC-8)。手机端(Kotlin / Room)与 PC companion(Python)照同一份实现。
> 改这里 = 一次原子提交同时改两端(ADR-014)。需求出处见 [`../docs/requirements.md`](../docs/requirements.md) 第 4、5 节。
>
> **状态(2026-12-07)**:手机端已实现并有单元测试(数据库 v5)。PC 端尚未实现 —— companion 目前不存任何东西。
> 同步协议(记录怎么在两端之间走)**还没定**,本文只定"一条记录长什么样、有哪些规则"。

## 1. 四层记录

| 层 | 是什么 | id | 时间锚点 | 手机端的表 |
|---|---|---|---|---|
| a 采集 | 原始采集。现在只有音频(加密切片) | UUID | `startTime` .. `endTime` | `recordings` |
| b 转写 | 转写段,**事实来源**(REC-2) | 手机本地自增(见 §6) | 所属采集的 `startTime` + 段内偏移 | `transcript_segments` |
| c 笔记 | 一段连贯内容:标题 + 摘要 + 条目(人物 / 决定 / 待办 / 关键事实) | UUID | `startMs` .. `endMs` | `notes` + `note_items` |
| d 页面 | 跨笔记的视图:每日摘要、人物页、项目页…… | UUID;另有自然键 (`kind`, `key`) | 可选 `startMs` .. `endMs` | `pages` |

所有时间都是 **epoch 毫秒(UTC)**。时间轴是各层共用的锚点,也是以后照片 / 视频接进来的地方(REC-7)。

**层与层怎么连(REC-1)**

- 页面 → 笔记、页面 → 页面、笔记 → 页面:走链接表(§4)。
- 笔记 → 转写:**不存链接**,用笔记自己的时间段 —— "`startMs`..`endMs` 之间的转写段"就是它的出处。
  条目可以带 `atMs`(这句话是什么时候说的),据此跳到那一刻的转写和音频。
  这样做是因为转写段的 id 是手机本地的,而且重转不改变时间;时间段在两端都成立。
- 转写 → 音频:`recordingId` + 段内偏移(已有)。

## 2. 笔记(c 层)

| 字段 | 类型 | 说明 |
|---|---|---|
| `id` | string (UUID) | 全局唯一,两端通用 |
| `startMs`, `endMs` | int | 覆盖的时间段,`endMs >= startMs` |
| `title` | string | |
| `summary` | string | |
| `language` | string? | 主要语言:`zh` / `en` / `mixed`;未知为空 |
| `sourceStamp` | int | 生成时所依据转写的"新鲜度":该时间段内转写的最新修改时间。之后该时间段出现更新的重转(`qwenAt > sourceStamp`)= 笔记过时,可以重新生成(NOTE-7) |
| `generator` | string? | 谁生成的(模型 / provider 标识)。用户手写为空;用户改一条生成的笔记时保留原值 |
| `provisional` | bool | 临时稿:PC 不可达时手机经远程 LLM 先写的(NOTE-12)。PC 的正式版可以替换它 —— 除非用户改过 |
| `userEdited` | bool | 用户改过。见 §5 规则 1 |
| `createdAt`, `updatedAt` | int | |
| `deletedAt` | int? | 墓碑。见 §5 规则 2 |
| `items` | 条目数组 | 见下,顺序有意义 |

**条目**

| 字段 | 类型 | 说明 |
|---|---|---|
| `id` | string (UUID) | 笔记每次重写时条目会整组重建,**id 会变** —— 不要在别处长期引用条目 id |
| `kind` | string | 开放集合:`person` / `decision` / `action` / `fact` |
| `text` | string | |
| `atMs` | int? | 证据时间(绝对)。未知为空 |
| `owner` | string? | 待办的负责人(听到的称呼) |
| `due` | string? | 待办的期限,ISO-8601 日期 |
| `done` | bool | 待办是否完成(用户状态) |

## 3. 页面(d 层)

| 字段 | 类型 | 说明 |
|---|---|---|
| `id` | string (UUID) | |
| `kind` | string | 开放集合(REC-6):`day` / `person` / `project`,以后加新主题不改表 |
| `key` | string | `kind` 内唯一的自然键。`day` = 本地日期 `2026-12-07`;`person` / `project` = 规范化后的名字。手机端列名是 `pageKey` |
| `title` | string | |
| `body` | string | Markdown |
| `startMs`, `endMs` | int? | 覆盖的时间段(`day` = 当天起止;人物 / 项目 = 首末次出现) |
| `generator`, `provisional`, `userEdited`, `createdAt`, `updatedAt`, `deletedAt` | | 同笔记 |

(`kind`, `key`) 相同 = 同一页。两端各自生成同一天的摘要时,靠自然键认出是同一页;怎么合并属于同步协议(未定)。

## 4. 链接

有向边:`(fromKind, fromId) —relation→ (toKind, toId)`,整条边是主键,重复写入无害。

- 端点的 kind:`capture` / `segment` / `note` / `page`
- `relation`(开放集合):

| 值 | 含义 | 例子 |
|---|---|---|
| `contains` | 页面汇总了这条记录 | 每日摘要 → 当天的笔记 |
| `mentions` | 记录里提到了这个人 / 项目 | 笔记 → 人物页 |
| `related` | 一般性的相关 | 页面 ↔ 页面 |

一条记录被删除时,和它有关的边(进、出)一起删。

## 5. 规则(两端都必须遵守)

1. **不覆盖用户的修改(REC-5)。** `userEdited = true` 的笔记 / 页面,生成器不得重写。
   勾选待办也算用户修改。用户改过的记录不再是 `provisional`。
   (转写层的用户修正还没有设计,目前不存在这种操作。)
2. **删除 = 墓碑。** 内容(标题、正文、条目、链接)真的清掉,只留 `id`、时间段 / 自然键、`deletedAt`。
   墓碑让删除能传到另一端,也挡住生成器把删掉的东西再生成出来。只有用户自己可以把它写回来。
3. **开放集合。** `kind` / `relation` 读到不认识的值:原样保留,不要丢、不要报错。
4. **转写是事实来源(REC-2)。** 笔记和页面随时可以由转写重建;它们不能包含转写里没有的事实。
5. **生成器要看写入结果。** 被规则 1、2 挡下不是错误,是正常结果(手机端 `SaveResult.Skipped`)。

## 6. 同步(预留,未定)

- 手机端的 `notes` / `pages` 有 `syncedAt` 列:PC 确认持有该版本的时间。空或早于 `updatedAt` = 还没同步。目前没有代码写它。
- **转写段的 id 是手机本地自增的,不能跨设备用。** 同步时用 `(recordingId, startMs)` 或另加全局 id,到定同步协议时决定。本模型里没有任何地方引用转写段 id。
- 冲突怎么办(两端都改了同一条)、`provisional` 怎么被替换、自然键相同而 id 不同的页面怎么合并:都留给同步协议。

## 7. 检索索引(各端自己的派生数据,不属于契约)

索引可以随时由记录重建,不同步、不备份。下面只是手机端的做法,PC 端可以用别的技术。

- SQLite FTS4(`search_fts`,porter 分词)+ 文档表 `search_docs`(类型、源记录 id、时间)。转写段、笔记、页面各算一条文档。
- **入库前自己分词**(`SearchText`):中日韩文字逐字一个 token,其余字母数字按词转小写;查中文词用短语查询要求相邻。
  含数字的长词会拆开(`13812345678` → `138123 45678`),否则 porter 会把长数字截断、电话号码互相撞车。
- **转写段的索引是事后追赶的**:录音服务照旧只写转写表;搜索前由 `SearchIndexer.catchUp()` 补上新段和重转过的段。
  笔记 / 页面则在写入的同一个事务里更新索引。
- 排序:相关度(稀有词权重大),同分时新的在前。先按时间取最近 5000 条命中再打分 —— 命中极多的宽泛查询应带时间范围。
- 三种查询模式:`ALL`(每个词都要有)、`ANY`(任一个)、`LOOSE`(整句自然语言,中文拆成相邻二字组)。

## 8. 手机端实现

| | 位置 |
|---|---|
| 表结构 | `app/src/main/java/com/jetzhu/aac/data/`:`NoteEntity` `PageEntity` `RecordLinkEntity` `SearchEntities` |
| 写入规则、检索入口 | `records/RecordStore.kt`(**所有写入都走它**,不要直接用 DAO) |
| 索引 | `records/SearchIndexer.kt`、`records/SearchText.kt` |
| 数据库升级 | `AacDatabase.MIGRATION_4_5`:只新建表,`recordings` / `transcript_segments` 不动 |
| 测试 | `app/src/test/`:`bash ./gradlew :app:testDebugUnitTest`(JVM 上跑,不需要手机) |
| 真机自测 | `adb shell am start -n com.jetzhu.aac.debug/com.jetzhu.aac.MainActivity --es aac_action records_search --es q "预算"`(debug 包;结果在 logcat) |

数据库不再有"迁移缺失就清库"的兜底:**改表必须写 Migration**,并在 `AacDatabaseMigrationTest` 里加上对应的升级路径。

## 9. 还没做

- 没有任何界面或功能在用记录库:还没有东西生成笔记 / 页面,问答也还没改成走检索(构建顺序第 2、3 步)。
- 手机按存储预算清理旧文字记录(STO-3)、音频保留期(STO-3a)。
- PC 端的存储与同步。
- 记录库和转写表一样,目前只受系统的整盘加密保护,没有单独加密。
