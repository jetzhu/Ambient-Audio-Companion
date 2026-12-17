package com.jetzhu.aac.stt.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContentRangeTest {
    @Test
    fun parses_a_normal_range() {
        assertEquals(ContentRange(0, 65535, 181_895_032), ContentRange.parse("bytes 0-65535/181895032"))
    }

    @Test
    fun unknown_total_is_not_accepted() {
        assertNull(ContentRange.parse("bytes 100-199/*"))
    }

    @Test
    fun case_and_spaces_do_not_matter() {
        assertEquals(ContentRange(100, 199, 1000), ContentRange.parse("  Bytes  100-199/1000 "))
        assertEquals(ContentRange(100, 199, 1000), ContentRange.parse("BYTES 100 - 199 / 1000"))
    }

    @Test
    fun bad_values_give_null() {
        assertNull(ContentRange.parse(null))
        assertNull(ContentRange.parse(""))
        assertNull(ContentRange.parse("bytes */1000"))
        assertNull(ContentRange.parse("bytes 10-5/1000"))
        assertNull(ContentRange.parse("bytes 0-999/999"))
        assertNull(ContentRange.parse("items 0-9/10"))
        assertNull(ContentRange.parse("bytes a-b/c"))
    }
}
