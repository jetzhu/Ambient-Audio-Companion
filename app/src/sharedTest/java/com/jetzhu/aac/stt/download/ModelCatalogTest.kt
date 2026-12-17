package com.jetzhu.aac.stt.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 内置的下载地址清单(设计第 5 节)本身对不对:哈希格式、网址、同组相邻、整包成员都在文件表里。 */
class ModelCatalogTest {
    private val hex64 = Regex("^[0-9a-f]{64}$")

    @Test
    fun every_file_has_a_lowercase_sha256_and_a_size() {
        for (spec in ModelCatalog.ALL) {
            assertTrue(spec.files.isNotEmpty())
            for (f in spec.files) {
                assertTrue("${spec.id}/${f.name}", hex64.matches(f.sha256))
                assertTrue(f.size > 0)
            }
        }
    }

    @Test
    fun sherpa_four_files_add_up() {
        assertEquals(4, ModelCatalog.SHERPA.files.size)
        assertEquals(199_056_205L, ModelCatalog.SHERPA.totalBytes)
        assertEquals(294_372_519L, ModelCatalog.PUNCT.totalBytes)
        assertEquals(1_354_082_624L, ModelCatalog.QWEN.totalBytes)
    }

    @Test
    fun every_url_is_https() {
        for (spec in ModelCatalog.ALL) for (s in spec.sources) {
            val urls = when (s) {
                is Source.PerFile -> s.urls.values
                is Source.Archive -> listOf(s.url)
            }
            for (u in urls) assertTrue(u, u.startsWith("https://"))
        }
    }

    @Test
    fun per_file_sources_only_name_files_of_the_model() {
        for (spec in ModelCatalog.ALL) {
            val names = spec.files.map { it.name }.toSet()
            for (s in spec.sources.filterIsInstance<Source.PerFile>()) {
                assertTrue("${spec.id}/${s.id}", names.containsAll(s.urls.keys))
            }
        }
    }

    @Test
    fun hf_and_hf_mirror_pin_the_same_commit() {
        val commit = Regex("/resolve/([0-9a-f]{40})/")
        for (spec in ModelCatalog.ALL) {
            val hf = spec.sources.filterIsInstance<Source.PerFile>().filter { it.urls.values.any { u -> u.startsWith("https://huggingface.co/") } }
            for (h in hf) {
                val mirrorId = h.id.replace("hf", "hfm")
                val m = spec.sources.first { it.id == mirrorId } as Source.PerFile
                for ((name, url) in h.urls) {
                    val c1 = commit.find(url)?.groupValues?.get(1)
                    val c2 = commit.find(m.urls.getValue(name))?.groupValues?.get(1)
                    assertNotNull(url, c1)
                    assertEquals(c1, c2)
                    assertEquals(url.removePrefix("https://huggingface.co/"), m.urls.getValue(name).removePrefix("https://hf-mirror.com/"))
                }
            }
        }
    }

    @Test
    fun sources_of_one_probe_group_are_next_to_each_other() {
        for (spec in ModelCatalog.ALL) {
            val groups = spec.sources.map { it.probeGroup }
            val seen = mutableSetOf<String>()
            var prev: String? = null
            for (g in groups) {
                if (g != prev) {
                    assertTrue("${spec.id}: 组 $g 不相邻", seen.add(g))
                }
                prev = g
            }
        }
    }

    @Test
    fun archive_members_map_to_model_files() {
        for (spec in ModelCatalog.ALL) {
            val names = spec.files.map { it.name }.toSet()
            for (a in spec.sources.filterIsInstance<Source.Archive>()) {
                assertTrue(a.members.isNotEmpty())
                assertTrue("${spec.id}/${a.id}", names.containsAll(a.members.values))
            }
        }
    }

    @Test
    fun cn_order_only_names_sources_good_in_china() {
        for (spec in ModelCatalog.ALL) for (id in spec.cnOrder) {
            val s = spec.sources.first { it.id == id }
            assertTrue("${spec.id}/$id", Region.CN in s.goodIn)
        }
    }

    @Test
    fun big_k2_tarballs_are_last_resort() {
        assertTrue(ModelCatalog.SHERPA.sources.first { it.id == "k2-gh" }.lastResort)
        assertTrue(ModelCatalog.PUNCT.sources.first { it.id == "k2-gh" }.lastResort)
    }

    // ---- 用户自己填的地址(设计第 11 节) ----

    @Test
    fun custom_url_shapes() {
        val zip = ModelCatalog.customSource(ModelCatalog.SHERPA, "https://lan.example/m/sherpa.zip")
        assertTrue(zip is ModelCatalog.Custom.Ok && zip.source is Source.Archive)
        val tbz = ModelCatalog.customSource(ModelCatalog.SHERPA, "https://lan.example/m/sherpa.tar.bz2") as ModelCatalog.Custom.Ok
        assertEquals(ArchiveFormat.TAR_BZ2, (tbz.source as Source.Archive).format)
        val prefix = ModelCatalog.customSource(ModelCatalog.SHERPA, "https://lan.example/m/sherpa/") as ModelCatalog.Custom.Ok
        val pf = prefix.source as Source.PerFile
        assertEquals("https://lan.example/m/sherpa/tokens.txt", pf.urls["tokens.txt"])
        assertEquals(4, pf.urls.size)
        assertEquals(SourceRanker.CUSTOM_ID, pf.id)
    }

    @Test
    fun custom_single_file_url_only_for_single_file_models() {
        val p = ModelCatalog.customSource(ModelCatalog.PUNCT, "https://lan.example/punct.onnx") as ModelCatalog.Custom.Ok
        assertEquals("https://lan.example/punct.onnx", (p.source as Source.PerFile).urls["model.onnx"])
        assertTrue(ModelCatalog.customSource(ModelCatalog.SHERPA, "https://lan.example/x.onnx") is ModelCatalog.Custom.Unsupported)
    }

    @Test
    fun custom_url_must_be_https() {
        assertTrue(ModelCatalog.customSource(ModelCatalog.PUNCT, "http://192.168.1.2/model.onnx") is ModelCatalog.Custom.NotHttps)
        assertNull(ModelCatalog.customSource(ModelCatalog.PUNCT, "  "))
    }

    @Test
    fun custom_url_that_okhttp_cannot_parse_is_refused_before_saving() {
        // 存下来以后每次测速 / 下载 OkHttp 都会抛 IllegalArgumentException
        assertTrue(ModelCatalog.customSource(ModelCatalog.PUNCT, "https://my host/model.onnx") is ModelCatalog.Custom.Invalid)
        assertTrue(ModelCatalog.customSource(ModelCatalog.PUNCT, "https://host:99999/model.onnx") is ModelCatalog.Custom.Invalid)
        assertTrue(ModelCatalog.customSource(ModelCatalog.PUNCT, "https://host:8443/model.onnx") is ModelCatalog.Custom.Ok)
    }
}
