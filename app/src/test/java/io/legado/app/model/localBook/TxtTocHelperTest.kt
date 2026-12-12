package io.legado.app.model.localBook

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.regex.Pattern

class TxtTocHelperTest {

    private data class RawRule(
        val id: Long,
        val enable: Boolean,
        val name: String,
        val rule: String,
        val serialNumber: Int,
    )

    private fun loadDefaultEnabledCandidates(): List<TxtTocHelper.RuleCandidate> {
        val candidates = listOf(
            File("src/main/assets/defaultData/txtTocRule.json"),
            File("app/src/main/assets/defaultData/txtTocRule.json")
        )
        val file = candidates.first { it.exists() }
        val type = object : TypeToken<List<RawRule>>() {}.type
        val list: List<RawRule> = Gson().fromJson(file.readText(Charsets.UTF_8), type)
        return list.filter { it.enable && it.rule.isNotBlank() }.map {
            TxtTocHelper.RuleCandidate(it.name, it.rule, it.id, it.serialNumber)
        }
    }

    @Test
    fun defaultRulesCompileAndMatchLongLightNovelTitles() {
        val rules = loadDefaultEnabledCandidates()
        assertTrue(rules.isNotEmpty())
        rules.forEach { Pattern.compile(it.rule, Pattern.MULTILINE) }

        val filler = "这是一段用来填充章节正文的测试文字，包含对话：“你好，第一章里提过这件事。”以及状态列表：\n" +
            "1、力量 100\n2、敏捷 80\n3、智力 95\n" +
            "这是普通段落。".repeat(30) + "\n"

        val sample = buildString {
            append("序章 命运的开端\n").append(filler)
            append("第一卷 领地改革篇\n")
            append("## 第1话 关于我转生到异世界成为极恶贵族却决定谦虚踏实地种田无双这件事（上）\n").append(filler)
            append("## 第2话 领地的财政危机与女仆长的秘密报告，还有来自王都的紧急信使\n").append(filler)
            append("间章 女仆视角的日常\n").append(filler)
            append("第3话 新的伙伴\n").append(filler)
            append("后记\n").append(filler)
        }

        val best = TxtTocHelper.selectBestRule(sample, rules)
        assertNotNull(best)
        val matched = ArrayList<String>()
        val m = best!!.matcher(sample)
        while (m.find()) {
            matched.add(TxtTocHelper.cleanChapterTitle(m.group()))
        }
        assertTrue("Expected prologue, got $matched", matched.any { it.startsWith("序章") })
        assertTrue("Expected long episode 1, got $matched", matched.any { it.startsWith("第1话 关于我转生到异世界") })
        assertTrue("Expected long episode 2, got $matched", matched.any { it.startsWith("第2话 领地的财政危机") })
        assertTrue("Expected interlude, got $matched", matched.any { it.startsWith("间章") })
        assertTrue("Expected afterword, got $matched", matched.any { it == "后记" })
        // Must not be hijacked by numbered list items or mid-sentence "第一章"
        assertTrue("Should not match numbered list items: $matched", matched.none { it.startsWith("1、") })
        assertTrue("Should not match mid-sentence 第一章: $matched", matched.none { it.contains("提过这件事") })
    }

    @Test
    fun cleanTitleAndStripLeadingTitle() {
        assertEquals("第12话 标题 测试", TxtTocHelper.cleanChapterTitle("　　### 第12话   标题  测试  "))
        val rawBody = "  ### 第12话 标题\n正文第一行\n正文第二行"
        assertEquals("正文第一行\n正文第二行", TxtTocHelper.stripLeadingTitle(rawBody, "第12话 标题"))
    }

    @Test
    fun parseFlexibleNumbers() {
        assertEquals(12L, TxtTocHelper.parseFlexibleNumber("12"))
        assertEquals(34L, TxtTocHelper.parseFlexibleNumber("３４"))
        assertEquals(123L, TxtTocHelper.parseFlexibleNumber("一百二十三"))
        assertEquals(2005L, TxtTocHelper.parseFlexibleNumber("两千零五"))
        assertEquals(10L, TxtTocHelper.parseFlexibleNumber("十"))
    }

    @Test
    fun longInlineTocDoesNotExhaustMatchBudget() {
        val rules = loadDefaultEnabledCandidates()
        val sample = buildString {
            for (i in 1..450) {
                append("第${i}章 目录项\n")
            }
            val body = "正文内容段落测试。".repeat(40) + "\n"
            for (i in 1..5) {
                append("第${i}章 真实正文标题\n").append(body)
            }
        }
        val best = TxtTocHelper.selectBestRule(sample, rules)
        assertNotNull("Expected rule to match even after 450-line inline TOC", best)
    }

    @Test
    fun matchesDecimalEpisodeBracketTagAndUnderlinedArbitraryTitles() {
        val rules = loadDefaultEnabledCandidates()
        val filler = "这是一段用于测试正文长度的普通段落文字。".repeat(25) + "\n"

        // 1. Decimal episode + 【話】 tag prefix
        val sample1 = buildString {
            append("【話】第一話：悪役転生\n").append(filler)
            append("第9话 决斗前夜\n").append(filler)
            append("第9.5话 女王的间章\n").append(filler)
            append("第10话 新的开始\n").append(filler)
        }
        val best1 = TxtTocHelper.selectBestRule(sample1, rules)
        assertNotNull(best1)
        val m1 = best1!!.matcher(sample1)
        val hits1 = ArrayList<String>()
        while (m1.find()) hits1.add(TxtTocHelper.cleanChapterTitle(m1.group()))
        assertEquals(4, hits1.size)
        assertTrue(hits1.any { it.contains("9.5") })

        // 2. Underlined arbitrary/unnumbered titles (like webnovel translations)
        val sample2 = buildString {
            append("这就是我的生存之道 1：涌现而出的存在记忆\n------------------------\n").append(filler)
            append("这就是我的生存之道 2：人渣实锤\n------------------------\n").append(filler)
            append("某位奴隶少女寄来的信\n------------------------\n").append(filler)
            append("这就是我的生存之道 终：结局\n------------------------\n").append(filler)
        }
        val best2 = TxtTocHelper.selectBestRule(sample2, rules)
        assertNotNull(best2)
        val m2 = best2!!.matcher(sample2)
        val hits2 = ArrayList<String>()
        while (m2.find()) hits2.add(TxtTocHelper.cleanChapterTitle(m2.group()))
        assertEquals(4, hits2.size)
        assertTrue(hits2.contains("某位奴隶少女寄来的信"))

        // Leading title + underline separator both stripped cleanly from body
        val raw = "某位奴隶少女寄来的信\n------------------------\n正文内容"
        assertEquals("正文内容", TxtTocHelper.stripLeadingTitle(raw, "某位奴隶少女寄来的信"))
    }

    @Test
    fun adaptiveFallbackHandlesUnnumberedIndentedNovel() {
        val rules = loadDefaultEnabledCandidates()
        val bodyPara = "　　这是一段标准的中文小说缩进正文，里面描写了人物的心理活动和环境变化，长度足够长。\n".repeat(12)
        val sample = buildString {
            append("初雪\n").append(bodyPara)
            append("樱花落下的夜晚\n").append(bodyPara)
            append("告别\n").append(bodyPara)
            append("黎明时分\n").append(bodyPara)
        }
        val best = TxtTocHelper.selectBestRule(sample, rules)
        assertNotNull("Expected adaptive unindented fallback to match", best)
        val m = best!!.matcher(sample)
        val hits = ArrayList<String>()
        while (m.find()) hits.add(TxtTocHelper.cleanChapterTitle(m.group()))
        assertEquals(listOf("初雪", "樱花落下的夜晚", "告别", "黎明时分"), hits)
    }

    @Test
    fun messyWildChineseWebnovelSplitsAccuratelyWithoutFalsePositives() {
        val rules = loadDefaultEnabledCandidates()
        val trapBody = buildString {
            append("　　第一卷竹简已经被他翻烂了，里面记载的功法残缺不全。\n")
            append("　　第三节车厢里挤满了乘客，空气闷热得很。\n")
            append("　　第一百章的内容我都忘了，你别再问了。\n")
            append("　　番外话先不说，咱们先谈正事。\n")
            append("　　后记起来自己忘带钥匙了，只好原路返回。\n")
            append("　　简介里写着他的名字，看起来平平无奇。\n")
            append("　　说完这句话，他转身离去\n")
            append("----------\n")
            append("　　与此同时，京城皇宫内。\n")
            append("1、力量 100\n2、敏捷 80\n3、灵力 999\n")
            append("　　普通正文内容。".repeat(25)).append("\n")
        }

        val wildBook = buildString {
            append("第一章 废柴少年\n").append(trapBody)
            append("正文 第2章 宗门大比\n").append(trapBody)
            append("VIP卷 第3章 秘境开启（求月票）\n").append(trapBody)
            append("4章 突破金丹\n").append(trapBody)
            append("五章：血战到底\n").append(trapBody)
            append("上架感言\n").append(trapBody)
            append("第6章 巅峰对决\n").append(trapBody)
            append("番外一 婚礼\n").append(trapBody)
            append("大结局\n").append(trapBody)
            append("完本感言\n").append(trapBody)
        }

        val best = TxtTocHelper.selectBestRule(wildBook, rules)
        assertNotNull(best)
        val m = best!!.matcher(wildBook)
        val hits = ArrayList<String>()
        while (m.find()) {
            val raw = m.group()
            if (!TxtTocHelper.isLikelyProseFalsePositive(raw)) {
                hits.add(TxtTocHelper.cleanChapterTitle(raw))
            }
        }
        assertEquals(
            listOf(
                "第一章 废柴少年",
                "正文 第2章 宗门大比",
                "VIP卷 第3章 秘境开启（求月票）",
                "4章 突破金丹",
                "五章：血战到底",
                "上架感言",
                "第6章 巅峰对决",
                "番外一 婚礼",
                "大结局",
                "完本感言",
            ),
            hits
        )
    }

    @Test
    fun handlesRealPhoneWildFormatsAndPirateDoubleHeadings() {
        val rules = loadDefaultEnabledCandidates()
        val filler = "　　测试正文段落内容。".repeat(30) + "\n"

        // 1. Pirate double headings (Arabic + Chinese numerals)
        assertTrue(TxtTocHelper.isDuplicateDoubleHeading("第300章麻袍加老", "第三百零二章麻袍加老"))
        assertTrue(TxtTocHelper.isDuplicateDoubleHeading("第302章法犸，夭夜，大会开始！【三更合一", "第三百零四章法犸，夭夜，大会开始！"))
        assertTrue(!TxtTocHelper.isDuplicateDoubleHeading("第一卷 轮回", "第一章 苹果"))

        // 2. Korean EP0000 / EP0001 format
        val epBook = buildString {
            append("====================EP0000\n").append(filler)
            append("EP0001\n").append(filler)
            append("EP0002\n").append(filler)
            append("EP0003\n").append(filler)
        }
        val epBest = TxtTocHelper.selectBestRule(epBook, rules)
        assertNotNull(epBest)
        val epHits = ArrayList<String>()
        val em = epBest!!.matcher(epBook)
        while (em.find()) epHits.add(TxtTocHelper.cleanChapterTitle(em.group()))
        assertEquals(listOf("EP0000", "EP0001", "EP0002", "EP0003"), epHits)

        // 3. JJWXC parenthesized summary containing period + no-space chapter title + book-name prefix
        assertTrue(!TxtTocHelper.isLikelyProseFalsePositive("第7章 親我一下(姜嘯傻了。...)"))
        assertTrue(!TxtTocHelper.isLikelyProseFalsePositive("第8章 喜歡麽。(他求她就會答應？...)"))
        assertTrue(!TxtTocHelper.isLikelyProseFalsePositive("第1章陨落的天才"))

        val prefixBook = buildString {
            append("猎艳群芳谱 第001章 按摩\n").append(filler)
            append("猎艳群芳谱 第002章 保释\n").append(filler)
            append("猎艳群芳谱 第003章 走过场\n").append(filler)
        }
        val prefixBest = TxtTocHelper.selectBestRule(prefixBook, rules)
        assertNotNull(prefixBest)
        val pm = prefixBest!!.matcher(prefixBook)
        var pCount = 0
        while (pm.find()) pCount++
        assertEquals(3, pCount)
    }

    @Test
    fun previewFromTextCountsChaptersLimitsSamplesAndReportsInvalidRegex() {
        val filler = "　　这是一段用于测试预览分章的正文段落内容。\n".repeat(10)
        val sample = buildString {
            for (i in 1..8) {
                append("  第${i}章   预览测试标题${i}\n").append(filler)
            }
        }

        // 1. Valid regex: counts all 8 chapters, limits sampleTitles to maxSamples (5), cleans titles
        val validResult = TextFile.previewFromText(
            sampleText = sample,
            ruleRegex = "^\\s*第\\d+章.*$",
            maxSamples = 5,
            isFullFile = true
        )
        assertNull(validResult.errorMsg)
        assertTrue(validResult.isFullFile)
        assertEquals(8, validResult.sampleChapterCount)
        assertEquals(
            listOf(
                "第1章 预览测试标题1",
                "第2章 预览测试标题2",
                "第3章 预览测试标题3",
                "第4章 预览测试标题4",
                "第5章 预览测试标题5",
            ),
            validResult.sampleTitles
        )

        // Custom maxSamples & isFullFile = false
        val partialResult = TextFile.previewFromText(
            sampleText = sample,
            ruleRegex = "^\\s*第\\d+章.*$",
            maxSamples = 3,
            isFullFile = false
        )
        assertNull(partialResult.errorMsg)
        assertFalse(partialResult.isFullFile)
        assertEquals(8, partialResult.sampleChapterCount)
        assertEquals(3, partialResult.sampleTitles.size)

        // 2. Invalid regex returns errorMsg cleanly without throwing
        val invalidResult = TextFile.previewFromText(
            sampleText = sample,
            ruleRegex = "^第([0-9+章"
        )
        assertEquals(0, invalidResult.sampleChapterCount)
        assertTrue(invalidResult.sampleTitles.isEmpty())
        assertNotNull(invalidResult.errorMsg)
        assertTrue(
            "Expected Chinese regex syntax error prefix, got ${invalidResult.errorMsg}",
            invalidResult.errorMsg!!.startsWith("正则语法错误：")
        )

        // 3. Valid regex matching nothing returns 0 hits and no error
        val zeroResult = TextFile.previewFromText(
            sampleText = sample,
            ruleRegex = "^Chapter\\s+\\d+$"
        )
        assertNull(zeroResult.errorMsg)
        assertEquals(0, zeroResult.sampleChapterCount)
        assertTrue(zeroResult.sampleTitles.isEmpty())

        // 4. Blank regex with fallback candidates auto-detects best rule
        val rules = loadDefaultEnabledCandidates()
        val autoResult = TextFile.previewFromText(
            sampleText = sample,
            ruleRegex = null,
            maxSamples = 4,
            fallbackCandidates = rules
        )
        assertNull(autoResult.errorMsg)
        assertEquals(8, autoResult.sampleChapterCount)
        assertEquals(4, autoResult.sampleTitles.size)
    }

    @Test
    fun previewFromTextStripsBomAndEnforcesTimeoutSafely() {
        val filler = "　　正文内容测试段落。\n".repeat(6)
        val bomSample = "\uFEFF第一章 带有BOM的标题\n${filler}第二章 后续章节\n$filler"
        val bomResult = TextFile.previewFromText(
            sampleText = bomSample,
            ruleRegex = "^第[一二三四五六七八九十\\d]+章.*$",
            maxSamples = 5
        )
        assertNull(bomResult.errorMsg)
        assertEquals(2, bomResult.sampleChapterCount)
        assertEquals(listOf("第一章 带有BOM的标题", "第二章 后续章节"), bomResult.sampleTitles)

        // Cooperative timeout & interruption on heavy multi-match input (daemon thread exits promptly)
        val heavySample = "第1章 重复行\n".repeat(200_000)
        val timeoutResult = TextFile.previewFromText(
            sampleText = heavySample,
            ruleRegex = "^.+$",
            maxSamples = 5,
            timeoutMs = 10L
        )
        assertEquals(0, timeoutResult.sampleChapterCount)
        assertTrue(timeoutResult.sampleTitles.isEmpty())
        assertEquals("正则匹配超时或过于复杂", timeoutResult.errorMsg)

        // Single-call catastrophic backtracking ReDoS must abort cleanly without wedging subsequent previews
        val redosResult = TextFile.previewFromText(
            sampleText = "a".repeat(80) + "!",
            ruleRegex = "^.*a.*a.*a.*a.*a.*b$",
            maxSamples = 5,
            timeoutMs = 50L
        )
        assertEquals(0, redosResult.sampleChapterCount)
        assertTrue(redosResult.sampleTitles.isEmpty())
        assertEquals("正则匹配超时或过于复杂", redosResult.errorMsg)

        // Immediately verify previewExecutor recovers cleanly for normal preview
        val recoveryResult = TextFile.previewFromText(
            sampleText = bomSample,
            ruleRegex = "^第[一二三四五六七八九十\\d]+章.*$",
            maxSamples = 5
        )
        assertNull(recoveryResult.errorMsg)
        assertEquals(2, recoveryResult.sampleChapterCount)
        assertEquals(listOf("第一章 带有BOM的标题", "第二章 后续章节"), recoveryResult.sampleTitles)
    }
}
