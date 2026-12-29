/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * Use of this source code is governed by the Apache License version 2 license, which can be found at the following link.
 *
 * https://github.com/open-ani/mediamp/blob/main/LICENSE
 */

package ffmpeg

import kotlin.test.Test
import kotlin.test.assertEquals

class LibassPkgConfigTest {
    @Test
    fun weakLinksTheNamedLibraries() {
        val freetype = """
            prefix=${'$'}{pcfiledir}/../..
            libdir=${'$'}{prefix}/lib

            Name: FreeType 2
            Libs: -L${'$'}{libdir} -lfreetype
            Libs.private: -lhvf -framework CoreText
        """.trimIndent()

        assertEquals(
            freetype.replace("Libs.private: -lhvf ", "Libs.private: -Wl,-weak-lhvf "),
            weakLinkLibrariesInPkgConfig(freetype, listOf("hvf")),
        )
    }

    @Test
    fun rewritesOnlyWholeTokens() {
        val content = "Libs.private: -lhvfx -lhvf2 -lfoo-lhvf -lhvf\nLibs: -lhvf"

        assertEquals(
            "Libs.private: -lhvfx -lhvf2 -lfoo-lhvf -Wl,-weak-lhvf\nLibs: -Wl,-weak-lhvf",
            weakLinkLibrariesInPkgConfig(content, listOf("hvf")),
        )
    }

    @Test
    fun leavesFilesWithoutTheLibrariesUnchanged() {
        val content = "Libs: -L/lib -lass -lharfbuzz -lfribidi"

        assertEquals(content, weakLinkLibrariesInPkgConfig(content, listOf("hvf")))
        assertEquals(content, weakLinkLibrariesInPkgConfig(content, emptyList()))
    }

    @Test
    fun isIdempotent() {
        val once = weakLinkLibrariesInPkgConfig("Libs.private: -lhvf", listOf("hvf"))

        assertEquals(once, weakLinkLibrariesInPkgConfig(once, listOf("hvf")))
    }
}
