package com.jetzhu.aac.records

/**
 * store_meta 里和"写笔记"有关的几个键。放在 records 包里,是因为写笔记的一方(notes 包)和
 * 删东西的一方([Forgetter])都要用,而 records 不依赖 notes。
 */
object MetaKeys {
    /** 某一天的日摘要是照哪些笔记写的(指纹@时间)。删掉它 = 这一天的摘要算过时,该重写。 */
    fun dayDigest(dayKey: String) = "notes.digest.$dayKey"

    /**
     * 这一天的笔记和摘要要重新看一遍(值是记下的时间)。忘掉一段之后记下:那一天剩下的转写要重新切段、重写笔记和摘要。
     * 自动写笔记平时只照看最近几天;有了这个记号,更早的那一天也会被照看到,写完就清掉。
     */
    fun dayRedo(dayKey: String) = DAY_REDO_PREFIX + dayKey

    const val DAY_REDO_PREFIX = "notes.redo."

    /**
     * 这部手机上的记录被整个抹掉过几次([PhoneEraser])。抹掉时别的键都清,只有它留着并加一。
     * 写笔记的一方问模型之前记下它,答复回来时变了 = 这期间记录被抹掉了,那份答复不能再写进库。
     */
    const val ERASE_EPOCH = "erase.epoch"

    /**
     * 从某台电脑取回它写的笔记、页面取到了哪个序号(sync-protocol.md §4c)。抹掉手机上的记录时**留着**:
     * 抹掉手机上的不等于要把电脑上的再下回来。
     */
    fun pullCursor(computerId: String) = PULL_PREFIX + computerId

    const val PULL_PREFIX = "sync.pull."
}
