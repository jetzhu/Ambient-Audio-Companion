package com.jetzhu.aac.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class PairCommandTest {
    @Test fun name_isQuoted_andShellCharactersDropped() {
        assertEquals("aac pair --name \"Pixel 4\"", PairCommand.forName("Pixel 4"))
        assertEquals("aac pair --name \"Galaxy S21 5G\"", PairCommand.forName("Galaxy  S21\t5G"))
        assertEquals("aac pair --name \"rm -rf HOME x\"", PairCommand.forName("\"; rm -rf \$HOME `x`"))
        assertEquals("aac pair --name \"小明的手机\"", PairCommand.forName("小明的手机"))
    }

    @Test fun emptyName_givesThePlainCommand() {
        assertEquals("aac pair", PairCommand.forName(null))
        assertEquals("aac pair", PairCommand.forName(" \$`'\" "))
    }
}
